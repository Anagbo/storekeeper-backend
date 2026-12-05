package com.storekeeper.api.auth;

import com.storekeeper.api.access.Capability;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * Shared phone (owner decision, 5 Dec 2026): the owner switches a phone to "several people sell on
 * this phone", per phone and per shop, and keeps its seller list. Every owner action needs
 * {@code manage_staff} in the owner's plan ({@code not_in_plan} otherwise).
 *
 * <p>A phone belongs to a shop here when a salesperson of that shop signed in on it. A seller is
 * a salesperson of the same shop; a removed or moved one drops off the list.
 *
 * <p>Never log a seller PIN, salt or hash.
 */
@ApplicationScoped
public class SharedPhones {

    private static final Logger LOG = Logger.getLogger(SharedPhones.class);

    /** Sellers of one phone in one shop who are still salespersons of that shop. Two parameters: device, shop. */
    static final String ACTIVE_SELLERS = """
            SELECT s.seller_user_id, u.name, s.salt, s.hash, s.pin_version, s.updated_at
            FROM device_sellers s
            JOIN membership m ON m.user_id = s.seller_user_id AND m.shop_id = s.shop_id AND m.role = 'salesperson'
            JOIN app_user u ON u.id = s.seller_user_id
            WHERE s.device_id = ? AND s.shop_id = ?
            ORDER BY u.name, u.id""";

    record Seller(UUID userId, String name, String salt, String hash, int pinVersion, Instant updatedAt) {
        boolean pinSet() {
            return hash != null;
        }

        @Override
        public String toString() {
            return "Seller[userId=" + userId + "]";
        }
    }

    @Inject
    AgroalDataSource dataSource;

    @Inject
    AuthClock clock;

    // ---------------------------------------------------------------- owner

    @Transactional
    public AuthApi.SharedPhone view(UUID ownerId, UUID shopId, UUID deviceId) {
        try (Connection c = dataSource.getConnection()) {
            requireOwnerAndPhone(c, ownerId, shopId, deviceId);
            List<AuthApi.OwnerSeller> sellers = sellers(c, deviceId, shopId).stream()
                    .map(s -> new AuthApi.OwnerSeller(s.userId().toString(), s.name(), s.pinSet())).toList();
            return new AuthApi.SharedPhone(deviceId.toString(), shopId.toString(), shared(c, deviceId, shopId),
                    sellers);
        } catch (SQLException e) {
            throw new IllegalStateException("shared phone view failed", e);
        }
    }

    /** Switching off keeps the sellers: the phone stops asking who is selling. */
    @Transactional
    public void setShared(UUID ownerId, UUID shopId, UUID deviceId, AuthApi.SharedSetting r) {
        if (r.shared() == null) {
            throw AuthFailure.invalid("shared");
        }
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerAndPhone(c, ownerId, shopId, deviceId);
            Sql.update(c, """
                    INSERT INTO device_shop (device_id, shop_id, shared, updated_at) VALUES (?, ?, ?, ?)
                    ON CONFLICT (device_id, shop_id) DO UPDATE SET shared = EXCLUDED.shared, updated_at = EXCLUDED.updated_at""",
                    deviceId, shopId, r.shared(), now);
            LOG.infof("owner %s set device %s in shop %s to %s", ownerId, deviceId, shopId,
                    r.shared() ? "shared" : "one person");
        } catch (SQLException e) {
            throw new IllegalStateException("set shared failed", e);
        }
    }

    /** Adds a salesperson of the shop to the phone's seller list (no PIN yet). Adding one twice changes nothing. */
    @Transactional
    public void addSeller(UUID ownerId, UUID shopId, UUID deviceId, AuthApi.NewSeller r) {
        UUID userId = AuthService.uuid(r.userId(), "userId");
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerAndPhone(c, ownerId, shopId, deviceId);
            requireSalespersonOf(c, userId, shopId);
            Sql.update(c, """
                    INSERT INTO device_shop (device_id, shop_id, updated_at) VALUES (?, ?, ?)
                    ON CONFLICT (device_id, shop_id) DO NOTHING""", deviceId, shopId, now);
            int n = Sql.update(c, """
                    INSERT INTO device_sellers (device_id, shop_id, seller_user_id, updated_at) VALUES (?, ?, ?, ?)
                    ON CONFLICT (device_id, shop_id, seller_user_id) DO NOTHING""", deviceId, shopId, userId, now);
            LOG.infof("owner %s %s seller %s on device %s in shop %s", ownerId, n == 1 ? "added" : "kept",
                    userId, deviceId, shopId);
        } catch (SQLException e) {
            throw new IllegalStateException("add seller failed", e);
        }
    }

    @Transactional
    public void removeSeller(UUID ownerId, UUID shopId, UUID deviceId, UUID userId) {
        try (Connection c = dataSource.getConnection()) {
            requireOwnerAndPhone(c, ownerId, shopId, deviceId);
            if (Sql.update(c, "DELETE FROM device_sellers WHERE device_id = ? AND shop_id = ? AND seller_user_id = ?",
                    deviceId, shopId, userId) == 0) {
                throw new AuthFailure(404, "not_found");
            }
            LOG.infof("owner %s removed seller %s from device %s in shop %s", ownerId, userId, deviceId, shopId);
        } catch (SQLException e) {
            throw new IllegalStateException("remove seller failed", e);
        }
    }

    /** Sets or resets a seller's PIN: hashed here, the plain PIN is not kept. A new version, now. */
    @Transactional
    public void setSellerPin(UUID ownerId, UUID shopId, UUID deviceId, UUID userId, AuthApi.SellerPin r) {
        if (!SellerPins.valid(r.pin())) {
            throw AuthFailure.invalid("pin");
        }
        SellerPins.Hashed h = SellerPins.hash(r.pin());
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerAndPhone(c, ownerId, shopId, deviceId);
            requireSeller(c, deviceId, shopId, userId);
            Sql.update(c, """
                    UPDATE device_sellers SET salt = ?, hash = ?, pin_version = pin_version + 1, updated_at = ?
                    WHERE device_id = ? AND shop_id = ? AND seller_user_id = ?""",
                    h.salt(), h.hash(), now, deviceId, shopId, userId);
            LOG.infof("owner %s set the seller PIN of %s on device %s in shop %s", ownerId, userId, deviceId, shopId);
        } catch (SQLException e) {
            throw new IllegalStateException("set seller pin failed", e);
        }
    }

    // ---------------------------------------------------------------- building blocks

    /**
     * 403 {@code owner_only} unless the caller owns the shop, 403 {@code not_in_plan} without
     * {@code manage_staff}, 404 {@code not_found} unless a salesperson of the shop signed in on the phone.
     */
    private static void requireOwnerAndPhone(Connection c, UUID ownerId, UUID shopId, UUID deviceId)
            throws SQLException {
        AuthService.requireOwnerOf(c, ownerId, shopId);
        AuthService.lockOwnerPlan(c, ownerId, Capability.MANAGE_STAFF);
        if (Sql.one(c, """
                SELECT 1 FROM device_user du
                JOIN membership m ON m.user_id = du.user_id AND m.shop_id = ? AND m.role = 'salesperson'
                WHERE du.device_id = ? LIMIT 1""", rs -> 1, shopId, deviceId) == null) {
            throw new AuthFailure(404, "not_found");
        }
    }

    private static void requireSalespersonOf(Connection c, UUID userId, UUID shopId) throws SQLException {
        if (Sql.one(c, "SELECT 1 FROM membership WHERE user_id = ? AND shop_id = ? AND role = 'salesperson'",
                rs -> 1, userId, shopId) == null) {
            throw new AuthFailure(404, "not_found");
        }
    }

    /** 404 unless {@code userId} is on the phone's seller list (and still a salesperson of the shop). */
    static Seller requireSeller(Connection c, UUID deviceId, UUID shopId, UUID userId) throws SQLException {
        return sellers(c, deviceId, shopId).stream().filter(s -> s.userId().equals(userId)).findFirst()
                .orElseThrow(() -> new AuthFailure(404, "not_found"));
    }

    static boolean shared(Connection c, UUID deviceId, UUID shopId) throws SQLException {
        return Boolean.TRUE.equals(Sql.one(c, "SELECT shared FROM device_shop WHERE device_id = ? AND shop_id = ?",
                rs -> rs.getBoolean(1), deviceId, shopId));
    }

    static List<Seller> sellers(Connection c, UUID deviceId, UUID shopId) throws SQLException {
        return Sql.list(c, ACTIVE_SELLERS,
                rs -> new Seller(Sql.uuid(rs, "seller_user_id"), rs.getString("name"), rs.getString("salt"),
                        rs.getString("hash"), rs.getInt("pin_version"), Sql.instant(rs, "updated_at")),
                deviceId, shopId);
    }
}
