package com.storekeeper.api.auth;

import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.Capability;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.ForbiddenException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * Shared phone (owner decision, 5 Dec 2026): the owner switches a phone to "several people sell on
 * this phone", per phone and per shop, and keeps its seller list. The owner's actions need
 * {@code manage_staff} in the owner's plan ({@code not_in_plan} otherwise), except taking access
 * away: switching shared off and removing a seller work on any plan.
 *
 * <p>A phone belongs to a shop here when a salesperson of that shop signed in on it. A seller is
 * a salesperson of the same shop; a removed or moved one drops off the list. Taking a seller off
 * the list flags the row ({@code removed_at}) instead of deleting it, so {@code soldBy} on a sale
 * they made earlier is still accepted ({@link #everSellerIds}).
 *
 * <p>Never log a seller PIN, salt or hash.
 */
@ApplicationScoped
public class SharedPhones {

    private static final Logger LOG = Logger.getLogger(SharedPhones.class);

    /**
     * Sellers of one phone in one shop who are on the list now (not removed) and still salespersons
     * of that shop. Two parameters: device, shop.
     */
    static final String ACTIVE_SELLERS = """
            SELECT s.seller_user_id, u.name, s.salt, s.hash, s.pin_version
            FROM device_sellers s
            JOIN membership m ON m.user_id = s.seller_user_id AND m.shop_id = s.shop_id AND m.role = 'salesperson'
            JOIN app_user u ON u.id = s.seller_user_id
            WHERE s.device_id = ? AND s.shop_id = ? AND s.removed_at IS NULL
            ORDER BY u.name, u.id""";

    /**
     * Takes sellers off phone lists: flagged, never deleted, with their seller PIN cleared (a new
     * PIN version). Followed by more conditions; the first two parameters are the time, twice.
     */
    static final String FLAG_REMOVED = """
            UPDATE device_sellers SET removed_at = ?, updated_at = ?, salt = NULL, hash = NULL,
                   pin_version = pin_version + 1
            WHERE removed_at IS NULL AND\s""";

    record Seller(UUID userId, String name, String salt, String hash, int pinVersion) {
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

    /**
     * Switching off keeps the sellers: the phone stops asking who is selling. Switching on needs
     * {@code manage_staff}; switching off works on any plan.
     */
    @Transactional
    public void setShared(UUID ownerId, UUID shopId, UUID deviceId, AuthApi.SharedSetting r) {
        if (r.shared() == null) {
            throw AuthFailure.invalid("shared");
        }
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerAndPhone(c, ownerId, shopId, deviceId, r.shared());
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

    /**
     * Adds a salesperson of the shop to the phone's seller list (no PIN yet). Adding one twice
     * changes nothing; adding a removed one again brings their row back, with no PIN.
     */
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
                    ON CONFLICT (device_id, shop_id, seller_user_id) DO UPDATE
                    SET removed_at = NULL, updated_at = EXCLUDED.updated_at
                    WHERE device_sellers.removed_at IS NOT NULL""", deviceId, shopId, userId, now);
            LOG.infof("owner %s %s seller %s on device %s in shop %s", ownerId, n == 1 ? "added" : "kept",
                    userId, deviceId, shopId);
        } catch (SQLException e) {
            throw new IllegalStateException("add seller failed", e);
        }
    }

    /**
     * Takes a seller off the list: flagged, not deleted. The phone stops offering them; a sale they
     * made earlier and the phone sends later is still accepted. Works on any plan.
     */
    @Transactional
    public void removeSeller(UUID ownerId, UUID shopId, UUID deviceId, UUID userId) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerAndPhone(c, ownerId, shopId, deviceId, false);
            if (Sql.update(c, FLAG_REMOVED + "device_id = ? AND shop_id = ? AND seller_user_id = ?",
                    now, now, deviceId, shopId, userId) == 0) {
                throw new AuthFailure(404, "not_found");
            }
            LOG.infof("owner %s removed seller %s from device %s in shop %s", ownerId, userId, deviceId, shopId);
        } catch (SQLException e) {
            throw new IllegalStateException("remove seller failed", e);
        }
    }

    /**
     * Sets or resets a seller's PIN: hashed here, the plain PIN is not kept. The PIN version goes
     * up, so a change the phone started from an older version is refused.
     */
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

    // ---------------------------------------------------------------- the phone itself

    /**
     * The calling phone's setting in one shop (the device in the token) and, only while it is
     * shared, its sellers with salt and hash, so it can check seller PINs offline.
     */
    @Transactional
    public AuthApi.PhoneSellers forPhone(Caller caller, UUID shopId) {
        try (Connection c = dataSource.getConnection()) {
            requireStillAllowed(c, caller, shopId);
            boolean shared = shared(c, caller.deviceId(), shopId);
            List<AuthApi.PhoneSeller> sellers = !shared ? List.of()
                    : sellers(c, caller.deviceId(), shopId).stream().map(SharedPhones::forPhone).toList();
            return new AuthApi.PhoneSellers(caller.deviceId().toString(), shopId.toString(), shared,
                    AuthApi.PinHashing.CURRENT, sellers);
        } catch (SQLException e) {
            throw new IllegalStateException("phone sellers failed", e);
        }
    }

    private static AuthApi.PhoneSeller forPhone(Seller s) {
        return new AuthApi.PhoneSeller(s.userId().toString(), s.name(), s.pinSet(), s.salt(), s.hash(),
                s.pinVersion(), SellerPins.ITERATIONS);
    }

    /**
     * A seller changed their PIN on the phone: the new salt and hash it computed, and the
     * {@code baseVersion} it started from. Only on a shared phone (403 {@code not_shared}), for one
     * of its sellers (404 {@code not_found}) whose first PIN the owner set (409
     * {@code seller_pin_not_set}). The PIN version decides, never a phone clock: when the stored
     * version is not {@code baseVersion} (the owner set or reset the PIN, or another change came
     * first) it is 409 {@code pin_version_conflict} and nothing changes; the phone downloads the
     * list again. Otherwise the new salt and hash are kept and the version goes up by one.
     */
    @Transactional
    public AuthApi.SellerPinState changeFromPhone(Caller caller, UUID userId, AuthApi.ChangedSellerPin r) {
        UUID shopId = AuthService.uuid(r.shopId(), "shopId");
        if (r.baseVersion() == null || r.baseVersion() < 0) {
            throw AuthFailure.invalid("baseVersion");
        }
        if (!SellerPins.isBase64(r.salt(), SellerPins.SALT_BYTES)) {
            throw AuthFailure.invalid("salt");
        }
        if (!SellerPins.isBase64(r.hash(), SellerPins.HASH_BYTES)) {
            throw AuthFailure.invalid("hash");
        }
        Instant now = clock.now();
        if (!caller.mayAccess(shopId)) {
            throw new ForbiddenException("shop not allowed");
        }
        try (Connection c = dataSource.getConnection()) {
            requireStillAllowed(c, caller, shopId);
            UUID deviceId = caller.deviceId();
            // Locks the setting row, so two changes for this phone are decided one after the other.
            Boolean shared = Sql.one(c, "SELECT shared FROM device_shop WHERE device_id = ? AND shop_id = ? FOR UPDATE",
                    rs -> rs.getBoolean(1), deviceId, shopId);
            if (!Boolean.TRUE.equals(shared)) {
                throw new AuthFailure(403, "not_shared");
            }
            Seller s = requireSeller(c, deviceId, shopId, userId);
            if (!s.pinSet()) {
                throw new AuthFailure(409, "seller_pin_not_set");
            }
            if (s.pinVersion() != r.baseVersion()) {
                LOG.infof("device %s sent a seller PIN for %s in shop %s from version %d, stored %d: refused",
                        deviceId, userId, shopId, r.baseVersion(), s.pinVersion());
                throw new AuthFailure(409, "pin_version_conflict");
            }
            // Only from the version read: an owner's set or reset in between makes this a conflict too.
            Integer version = Sql.one(c, """
                    UPDATE device_sellers SET salt = ?, hash = ?, pin_version = pin_version + 1, updated_at = ?
                    WHERE device_id = ? AND shop_id = ? AND seller_user_id = ? AND pin_version = ?
                    RETURNING pin_version""", rs -> rs.getInt(1), r.salt(), r.hash(), now, deviceId, shopId, userId,
                    r.baseVersion());
            if (version == null) {
                throw new AuthFailure(409, "pin_version_conflict");
            }
            LOG.infof("device %s changed the seller PIN of %s in shop %s", deviceId, userId, shopId);
            return new AuthApi.SellerPinState(userId.toString(), version);
        } catch (SQLException e) {
            throw new IllegalStateException("change seller pin failed", e);
        }
    }

    /**
     * 403 unless the caller still has their role in the shop and their device is not blocked (a
     * token can be up to 15 minutes old), the same check as sync.
     */
    private static void requireStillAllowed(Connection c, Caller caller, UUID shopId) throws SQLException {
        if (!caller.mayAccess(shopId) || Sql.one(c, """
                SELECT 1 WHERE EXISTS (SELECT 1 FROM membership WHERE user_id = ? AND shop_id = ? AND role = ?)
                  AND NOT EXISTS (SELECT 1 FROM device WHERE id = ? AND revoked_at IS NOT NULL)""",
                rs -> 1, caller.userId(), shopId, caller.role().claim(), caller.deviceId()) == null) {
            throw new ForbiddenException("access ended");
        }
    }

    // ---------------------------------------------------------------- building blocks

    /**
     * 403 {@code owner_only} unless the caller owns the shop, 403 {@code not_in_plan} without
     * {@code manage_staff}, 404 {@code not_found} unless a salesperson of the shop signed in on the phone.
     */
    private static void requireOwnerAndPhone(Connection c, UUID ownerId, UUID shopId, UUID deviceId)
            throws SQLException {
        requireOwnerAndPhone(c, ownerId, shopId, deviceId, true);
    }

    /**
     * As above; {@code planChecked} false skips the plan: taking access away (shared off, removing a
     * seller) is never refused for plan reasons (owner decision, 5 Dec 2026).
     */
    private static void requireOwnerAndPhone(Connection c, UUID ownerId, UUID shopId, UUID deviceId,
            boolean planChecked) throws SQLException {
        AuthService.requireOwnerOf(c, ownerId, shopId);
        if (planChecked) {
            AuthService.lockOwnerPlan(c, ownerId, Capability.MANAGE_STAFF);
        }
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

    /**
     * Everyone who is or ever was on a phone's seller list in a shop: removed ones, people since
     * removed from the shop, and whether or not the phone is shared now. Used by sync for soldBy.
     */
    public static java.util.Set<UUID> everSellerIds(Connection c, UUID deviceId, UUID shopId) throws SQLException {
        return java.util.Set.copyOf(Sql.list(c,
                "SELECT seller_user_id FROM device_sellers WHERE device_id = ? AND shop_id = ?",
                rs -> Sql.uuid(rs, "seller_user_id"), deviceId, shopId));
    }

    /** True when the owner switched this phone to shared in this shop. */
    public static boolean shared(Connection c, UUID deviceId, UUID shopId) throws SQLException {
        return Boolean.TRUE.equals(Sql.one(c, "SELECT shared FROM device_shop WHERE device_id = ? AND shop_id = ?",
                rs -> rs.getBoolean(1), deviceId, shopId));
    }

    static List<Seller> sellers(Connection c, UUID deviceId, UUID shopId) throws SQLException {
        return Sql.list(c, ACTIVE_SELLERS,
                rs -> new Seller(Sql.uuid(rs, "seller_user_id"), rs.getString("name"), rs.getString("salt"),
                        rs.getString("hash"), rs.getInt("pin_version")),
                deviceId, shopId);
    }
}
