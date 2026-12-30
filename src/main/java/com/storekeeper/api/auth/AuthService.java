package com.storekeeper.api.auth;

import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Plan;
import com.storekeeper.api.access.Plans;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.auth.AuthApi.Session;
import com.storekeeper.api.sync.PriceLevels;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Registration, sign-in, PIN changes and refresh tokens (design sections 11 and 13).
 *
 * <p>Never log a PIN, a recovery code, a refresh token or a full phone number
 * ({@link Phones#mask}).
 */
@ApplicationScoped
public class AuthService {

    private static final Logger LOG = Logger.getLogger(AuthService.class);
    private static final Pattern PIN = Pattern.compile("[0-9]{6}");
    private static final Pattern COUNTRY = Pattern.compile("[A-Z]{2}");
    private static final int MAX_TEXT = 100;
    static final int MAX_FAILED = 5;
    static final Duration LOCK = Duration.ofMinutes(15);
    /** A phone not seen for longer than this is left out of the owner's device list. */
    static final Duration OLD_DEVICE = Duration.ofDays(30);

    /** How long a refresh token family lives: idle (sliding) and absolute. */
    public record Lifetime(Duration idle, Duration absolute) {
        public static Lifetime of(Role role) {
            return switch (role) {
                case OWNER, VIEWER -> new Lifetime(Duration.ofDays(30), Duration.ofDays(180));
                case SALESPERSON -> new Lifetime(Duration.ofDays(14), Duration.ofDays(90));
            };
        }
    }

    /** What the user may do now, read from memberships. */
    record Access(Role role, List<AuthApi.Shop> shops) {
        List<UUID> shopIds() {
            return shops.stream().map(s -> UUID.fromString(s.id())).toList();
        }

        List<String> shopIdTexts() {
            return shops.stream().map(AuthApi.Shop::id).toList();
        }
    }

    record User(UUID id, String phone, String pinHash, boolean mustChangePin, Instant tempPinExpiresAt,
            Instant lockedUntil, Instant disabledAt) {

        /** A temp PIN from support that is past its time; never true for any other PIN. */
        boolean tempPinExpired(Instant now) {
            return tempPinExpiresAt != null && !now.isBefore(tempPinExpiresAt);
        }
    }

    @Inject
    AgroalDataSource dataSource;

    @Inject
    AuthClock clock;

    @Inject
    AccessTokens accessTokens;

    @Inject
    MeterRegistry metrics;

    @Inject
    PilotOwners pilotOwners;

    /** Every flow below that hashes a PIN or recovery code takes a permit before its first database call. */
    @Inject
    HashGate hashes;

    /** The fixed log message and counter name for each use of the refresh grace window. */
    public static final String REFRESH_GRACE_USED = "refresh_grace_used";

    /** How long after a rotation the same device may present the old token again (weak networks). */
    @ConfigProperty(name = "auth.refresh.grace", defaultValue = "PT120S")
    Duration refreshGrace;

    // ---------------------------------------------------------------- registration

    /**
     * Only a number on the pilot owner list ({@link PilotOwners}) may register. Any other number is
     * refused before the database is touched, with the answer a taken number gets (409
     * {@code registration_failed}) and after the same hash work, so a stranger learns nothing.
     */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public Session registerShop(AuthApi.RegisterShop r) {
        String phone = phone(r.phone());
        String pin = chosenPin(r.pin(), "pin");
        String name = text(r.name(), "name");
        UUID userId = canonicalUuid(r.userId(), "userId");
        UUID shopId = uuid(r.shopId(), "shopId");
        String shopName = text(r.shopName(), "shopName");
        String country = country(r.country());
        UUID deviceId = uuid(r.deviceId(), "deviceId");
        String deviceName = text(r.deviceName(), "deviceName");
        boolean listed = pilotOwners.mayRegister(phone); // before any hashing or database work
        // Hashed before a database connection is taken. A refused number does the same work as a
        // taken one, so the time of the answer tells nothing either.
        String pinHash;
        NewCode code;
        try (HashGate.Permit permit = hashes.enter()) {
            pinHash = SecretHash.hash(pin);
            code = NewCode.make();
        }
        if (!listed) {
            LOG.infof("registration refused for phone %s: not on the pilot owner list", Phones.mask(phone));
            throw new RegistrationRefused("registration_failed");
        }
        return registerShop(phone, pinHash, code, name, userId, shopId, shopName, country, deviceId, deviceName);
    }

    private Session registerShop(String phone, String pinHash, NewCode code, String name, UUID userId, UUID shopId,
            String shopName, String country, UUID deviceId, String deviceName) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireUsableDevice(c, null, deviceId);
            // The phone's own id becomes the user id, so records made before sign-up carry it already.
            if (Sql.update(c, """
                    INSERT INTO app_user (id, phone, pin_hash, name, created_at, role) VALUES (?, ?, ?, ?, ?, 'owner')
                    ON CONFLICT DO NOTHING""", userId, phone, pinHash, name, now) == 0) {
                boolean phoneTaken = Sql.one(c, "SELECT 1 FROM app_user WHERE phone = ?", rs -> 1, phone) != null;
                LOG.infof("registration refused for phone %s", Phones.mask(phone));
                throw new RegistrationRefused(phoneTaken ? "registration_failed" : "user_id_taken");
            }
            if (Sql.update(c, """
                    INSERT INTO shop (id, name, country, created_at) VALUES (?, ?, ?, ?)
                    ON CONFLICT (id) DO NOTHING""", shopId, shopName, country, now) == 0) {
                LOG.infof("registration refused for phone %s", Phones.mask(phone));
                // Nothing kept: the user row is rolled back with the transaction.
                throw new RegistrationRefused("registration_failed");
            }
            ShopCodes.ensure(c, shopId);
            PriceLevels.createBase(c, shopId);
            Sql.update(c, "INSERT INTO membership (user_id, shop_id, role, created_at) VALUES (?, ?, 'owner', ?)",
                    userId, shopId, now);
            storeRecoveryCode(c, userId, code, now);
            Access access = access(c, userId);
            attachDevice(c, userId, deviceId, deviceName, now);
            LOG.infof("registered shop %s for user %s (phone %s)", shopId, userId, Phones.mask(phone));
            return issue(c, userId, access, deviceId, null, null, now, code.code());
        } catch (SQLException e) {
            throw new IllegalStateException("register failed", e);
        }
    }

    /**
     * Same answer for a phone or a shop id that already exists ({@code registration_failed});
     * {@code user_id_taken} for a user id that does. Not an {@link AuthFailure}, so the
     * transaction rolls back and a half-made registration is not kept.
     */
    static final class RegistrationRefused extends jakarta.ws.rs.WebApplicationException {
        RegistrationRefused(String code) {
            super(code, jakarta.ws.rs.core.Response.status(409)
                    .type(jakarta.ws.rs.core.MediaType.APPLICATION_JSON)
                    .entity(java.util.Map.of("error", code)).build());
        }
    }

    // ---------------------------------------------------------------- sign-in

    @Transactional(dontRollbackOn = AuthFailure.class)
    public Session login(AuthApi.Login r) {
        String phone = phone(r.phone());
        String pin = pin(r.pin(), "pin");
        UUID deviceId = uuid(r.deviceId(), "deviceId");
        String deviceName = text(r.deviceName(), "deviceName");
        Instant now = clock.now();
        // The stored hash is read first, so the check runs with the connection held: one permit caps that.
        try (HashGate.Permit permit = hashes.enter(); Connection c = dataSource.getConnection()) {
            User user = checkPin(c, phone, pin, deviceId, now);
            // After the PIN check, so a removed number cannot be found by trying numbers.
            Access access = access(c, user.id());
            requireAppKnowsRole(access.role(), r.knownRoles());
            if (user.mustChangePin()) {
                throw AuthFailure.pinChangeRequired(access.role());
            }
            attachDevice(c, user.id(), deviceId, deviceName, now);
            AuthAudit.history(c, AuthAudit.SIGN_IN_OK, user.id(), deviceId, now);
            return issue(c, user.id(), access, deviceId, null, null, now, null);
        } catch (SQLException e) {
            throw new IllegalStateException("login failed", e);
        }
    }

    /**
     * Changes the PIN (also a temp PIN) and signs in. Other sessions end. An owner who replaces a
     * temp PIN from support and has no recovery code left gets a new one, returned once; so does a
     * viewer who replaces any temp PIN.
     */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public Session changePin(AuthApi.ChangePin r) {
        String phone = phone(r.phone());
        String pin = pin(r.pin(), "pin");
        String newPin = chosenPin(r.newPin(), "newPin");
        UUID deviceId = uuid(r.deviceId(), "deviceId");
        String deviceName = text(r.deviceName(), "deviceName");
        if (newPin.equals(pin)) {
            throw AuthFailure.invalid("newPin");
        }
        Instant now = clock.now();
        // The new PIN is hashed only once the old one is right, so a wrong guess costs one hash, not two.
        try (HashGate.Permit permit = hashes.enter(); Connection c = dataSource.getConnection()) {
            User user = checkPin(c, phone, pin, deviceId, now);
            Access access = access(c, user.id());
            requireAppKnowsRole(access.role(), r.knownRoles()); // before the PIN is changed
            requireUsableDevice(c, user.id(), deviceId);
            setPinHash(c, user.id(), SecretHash.hash(newPin), false);
            revokeUserTokens(c, user.id(), now);
            attachDevice(c, user.id(), deviceId, deviceName, now);
            AuthAudit.history(c, AuthAudit.PIN_CHANGED, user.id(), deviceId, now);
            LOG.infof("user %s changed their PIN", user.id());
            String newCode = null;
            // An owner's temp PIN comes from support, whose reset cancelled the old code. A viewer's comes
            // from the owner of the account: the code he may have worked until now, so that a reset alone
            // could not lock him out, and is replaced here.
            boolean codeDue = user.mustChangePin() && switch (access.role()) {
                case OWNER -> !hasRecoveryCode(c, user.id());
                case VIEWER -> true;
                case SALESPERSON -> false;
            };
            if (codeDue) {
                cancelRecoveryCode(c, user.id(), now);
                NewCode next = NewCode.make();
                storeRecoveryCode(c, user.id(), next, now);
                newCode = next.code();
            }
            return issue(c, user.id(), access, deviceId, null, null, now, newCode);
        } catch (SQLException e) {
            throw new IllegalStateException("change pin failed", e);
        }
    }

    /** Resets an owner's or a viewer's PIN with their one-time recovery code and issues a new code. */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public Session recoverOwnerPin(AuthApi.RecoverOwnerPin r) {
        String phone = phone(r.phone());
        String code = RecoveryCodes.normalise(r.recoveryCode());
        String newPin = chosenPin(r.newPin(), "newPin");
        UUID deviceId = uuid(r.deviceId(), "deviceId");
        String deviceName = text(r.deviceName(), "deviceName");
        Instant now = clock.now();
        // The new PIN and code are hashed only once the code is right, so a wrong guess costs one hash.
        try (HashGate.Permit permit = hashes.enter(); Connection c = dataSource.getConnection()) {
            User user = lockUser(c, phone);
            if (user == null) {
                SecretHash.burn(code);
                throw AuthFailure.invalidCredentials();
            }
            String stored = Sql.one(c, "SELECT code_hash FROM recovery_code WHERE user_id = ? AND used_at IS NULL",
                    rs -> rs.getString(1), user.id());
            boolean ok = stored != null && !code.isEmpty() ? SecretHash.matches(code, stored) : SecretHash.burn(code);
            // A PIN lockout does not block recovery: an owner who forgot the PIN usually
            // locks it first. The code has about 59 bits and the rate limits still apply.
            if (user.disabledAt() != null || !ok) {
                failed(c, user, AuthAudit.RECOVERY_FAILED, deviceId, now);
                throw AuthFailure.invalidCredentials();
            }
            Access access = access(c, user.id());
            boolean mayRecover = switch (access.role()) {
                case OWNER, VIEWER -> true;
                case SALESPERSON -> false; // is given no recovery code
            };
            if (!mayRecover) {
                throw AuthFailure.invalidCredentials();
            }
            requireAppKnowsRole(access.role(), r.knownRoles()); // before the code is used up
            requireUsableDevice(c, user.id(), deviceId);
            cancelRecoveryCode(c, user.id(), now);
            setPinHash(c, user.id(), SecretHash.hash(newPin), false);
            revokeUserTokens(c, user.id(), now);
            NewCode next = NewCode.make();
            storeRecoveryCode(c, user.id(), next, now);
            attachDevice(c, user.id(), deviceId, deviceName, now);
            AuthAudit.history(c, AuthAudit.PIN_RECOVERED, user.id(), deviceId, now);
            LOG.infof("user %s reset their PIN with a recovery code", user.id());
            return issue(c, user.id(), access, deviceId, null, null, now, next.code());
        } catch (SQLException e) {
            throw new IllegalStateException("recover failed", e);
        }
    }

    /** The phone of a signed-in user, for the per-phone rate limit; 401 if the user is gone. */
    @Transactional
    public String phoneOf(UUID userId) {
        try (Connection c = dataSource.getConnection()) {
            String phone = Sql.one(c, "SELECT phone FROM app_user WHERE id = ?", rs -> rs.getString(1), userId);
            if (phone == null) {
                throw AuthFailure.invalidCredentials();
            }
            return phone;
        } catch (SQLException e) {
            throw new IllegalStateException("phone lookup failed", e);
        }
    }

    /**
     * A signed-in owner or viewer replaces their recovery code, proving it with the current PIN
     * (same lockout as sign-in). The old code stops working; the new one is returned once.
     * An {@code auth_audit} row is written in the same transaction; {@code deviceId} (from the
     * access token) may be null.
     */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public AuthApi.RecoveryCode newRecoveryCode(UUID ownerId, UUID deviceId, AuthApi.NewRecoveryCode r) {
        String pin = pin(r.pin(), "pin");
        Instant now = clock.now();
        try (HashGate.Permit permit = hashes.enter()) {
            NewCode next = NewCode.make(); // hashed before the connection is taken
            return newRecoveryCode(ownerId, deviceId, pin, next, now);
        }
    }

    private AuthApi.RecoveryCode newRecoveryCode(UUID ownerId, UUID deviceId, String pin, NewCode next, Instant now) {
        try (Connection c = dataSource.getConnection()) {
            String phone = Sql.one(c, "SELECT phone FROM app_user WHERE id = ?", rs -> rs.getString(1), ownerId);
            if (phone == null) {
                throw AuthFailure.invalidCredentials();
            }
            User user = checkPin(c, phone, pin, deviceId, now);
            if (user.mustChangePin()) {
                throw new AuthFailure(403, "pin_change_required");
            }
            if (!hasRole(c, user.id(), Role.OWNER) && !hasRole(c, user.id(), Role.VIEWER)) {
                AuthFailure removal = AccessReasons.removal(c, user.id()); // the PIN was right
                throw removal != null ? removal : new AuthFailure(403, "owner_only");
            }
            int replaced = cancelRecoveryCode(c, user.id(), now);
            storeRecoveryCode(c, user.id(), next, now);
            // For a viewer the row has no shop: it is about their account, not about a shop of theirs.
            AuthAudit.record(c, AuthAudit.OWNER_NEW_RECOVERY_CODE, AuthAudit.firstOwnedShop(c, user.id()),
                    user.id(), deviceId, now);
            LOG.infof("user %s made a new recovery code (%s)", user.id(),
                    replaced == 0 ? "had none" : "old code invalidated");
            return new AuthApi.RecoveryCode(next.code());
        } catch (SQLException e) {
            throw new IllegalStateException("new recovery code failed", e);
        }
    }

    // ---------------------------------------------------------------- refresh tokens

    record StoredToken(UUID id, UUID userId, UUID deviceId, UUID familyId, Instant expiresAt,
            Instant absoluteExpiresAt, Instant rotatedAt, Instant revokedAt, UUID replacedBy,
            Instant deviceRevokedAt, boolean deviceLinked, Instant userDisabledAt) {

        /** Not revoked (itself, its device or its user) and not expired. Says nothing about rotation. */
        boolean live(Instant now) {
            return revokedAt == null && deviceRevokedAt == null && userDisabledAt == null && deviceLinked
                    && now.isBefore(expiresAt) && now.isBefore(absoluteExpiresAt);
        }
    }

    /**
     * Rotates a refresh token. Reusing one that was already rotated revokes its whole
     * family, except in the grace window (see {@link #graceApplies}). Memberships are
     * read again, so role and shops are current.
     */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public Session refresh(String refreshToken, String rawDeviceId) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw AuthFailure.invalidRefresh();
        }
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            StoredToken t = findToken(c, refreshToken);
            if (t == null) {
                throw AuthFailure.invalidRefresh();
            }
            if (t.rotatedAt() != null) {
                if (graceApplies(c, t, rawDeviceId, now)) {
                    Access access = accessOrNull(c, t.userId());
                    if (access == null) {
                        throw refreshRefusal(c, t);
                    }
                    // The earlier replacement never reached the phone: revoke it, issue another.
                    Sql.update(c, "UPDATE refresh_token SET revoked_at = ? WHERE id = ?", now, t.replacedBy());
                    UUID next = UUID.randomUUID();
                    Sql.update(c, "UPDATE refresh_token SET replaced_by = ? WHERE id = ?", next, t.id());
                    Sql.update(c, "UPDATE device SET last_seen_at = ? WHERE id = ?", now, t.deviceId());
                    // One countable line per use, with a fixed name; never a token.
                    LOG.warnf("%s shop=%s device=%s user=%s family=%s after=%ss", REFRESH_GRACE_USED,
                            String.join(",", access.shopIdTexts()), t.deviceId(), t.userId(), t.familyId(),
                            Duration.between(t.rotatedAt(), now).toSeconds());
                    metrics.counter(REFRESH_GRACE_USED).increment();
                    return issue(c, next, t.userId(), access, t.deviceId(), t.familyId(), t.absoluteExpiresAt(),
                            now, null);
                }
                int n = Sql.update(c, "UPDATE refresh_token SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL",
                        now, t.familyId());
                LOG.warnf("refresh token reused for user %s on device %s: family %s revoked (%d live)",
                        t.userId(), t.deviceId(), t.familyId(), n);
                throw refreshRefusal(c, t);
            }
            // A removal or a block also revoked the token: say why, not only that it is dead.
            if (!t.live(now)) {
                throw refreshRefusal(c, t);
            }
            Access access = accessOrNull(c, t.userId());
            if (access == null) {
                throw refreshRefusal(c, t);
            }
            UUID next = UUID.randomUUID();
            Sql.update(c, "UPDATE refresh_token SET rotated_at = ?, replaced_by = ? WHERE id = ?", now, next, t.id());
            Sql.update(c, "UPDATE device SET last_seen_at = ? WHERE id = ?", now, t.deviceId());
            return issue(c, next, t.userId(), access, t.deviceId(), t.familyId(), t.absoluteExpiresAt(), now, null);
        } catch (SQLException e) {
            throw new IllegalStateException("refresh failed", e);
        }
    }

    /**
     * A rotated token presented again gets a fresh replacement, instead of revoking the
     * family, when: it comes from the same device id, within {@link #refreshGrace} of its
     * rotation, the token is otherwise live, and its replacement was never used (nor revoked).
     * The window counts from the first rotation, so repeating it does not stretch it.
     */
    private boolean graceApplies(Connection c, StoredToken t, String rawDeviceId, Instant now) throws SQLException {
        if (rawDeviceId == null || !rawDeviceId.equalsIgnoreCase(t.deviceId().toString())
                || t.replacedBy() == null || !t.live(now)
                || !now.isBefore(t.rotatedAt().plus(refreshGrace))) {
            return false;
        }
        Boolean unused = Sql.one(c, """
                SELECT rotated_at IS NULL AND revoked_at IS NULL FROM refresh_token
                WHERE id = ? AND family_id = ? FOR UPDATE""",
                rs -> rs.getBoolean(1), t.replacedBy(), t.familyId());
        return Boolean.TRUE.equals(unused);
    }

    /** Ends the sign-in this token belongs to. Unknown tokens are ignored. */
    @Transactional
    public void logout(String refreshToken) {
        logout(refreshToken, false);
    }

    /**
     * Ends the sign-in this token belongs to. With {@code unlinkDevice}, also undoes the token's
     * link to its phone: {@code device_user.last_login_at} goes back to the person's previous
     * sign-in there (an earlier token of another family), or the row is deleted if there was none.
     * Nothing else changes (PIN, recovery code, other families, other users, the phone itself).
     * Unknown tokens are ignored; an expired or revoked one unlinks nothing.
     */
    @Transactional
    public void logout(String refreshToken, boolean unlinkDevice) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return;
        }
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            if (unlinkDevice) {
                // The phone first, as attachDevice and revokeDevice do, so this cannot race a revoke.
                UUID deviceId = Sql.one(c, "SELECT device_id FROM refresh_token WHERE token_hash = ?",
                        rs -> Sql.uuid(rs, "device_id"), SecretHash.tokenHash(refreshToken));
                if (deviceId == null) {
                    return;
                }
                Sql.one(c, "SELECT 1 FROM device WHERE id = ? FOR UPDATE", rs -> 1, deviceId);
            }
            StoredToken t = findToken(c, refreshToken);
            if (t == null) {
                return;
            }
            boolean unlink = unlinkDevice && t.revokedAt() == null
                    && now.isBefore(t.expiresAt()) && now.isBefore(t.absoluteExpiresAt());
            Sql.update(c, "UPDATE refresh_token SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL",
                    now, t.familyId());
            if (unlink) {
                unlinkDevice(c, t);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("logout failed", e);
        }
    }

    private static void unlinkDevice(Connection c, StoredToken t) throws SQLException {
        Instant previous = Sql.one(c, """
                SELECT max(created_at) AS previous FROM refresh_token
                WHERE user_id = ? AND device_id = ? AND family_id <> ?""",
                rs -> Sql.instant(rs, "previous"), t.userId(), t.deviceId(), t.familyId());
        if (previous == null) {
            Sql.update(c, "DELETE FROM device_user WHERE device_id = ? AND user_id = ?", t.deviceId(), t.userId());
        } else {
            Sql.update(c, "UPDATE device_user SET last_login_at = ? WHERE device_id = ? AND user_id = ?",
                    previous, t.deviceId(), t.userId());
        }
    }

    private static StoredToken findToken(Connection c, String raw) throws SQLException {
        return Sql.one(c, """
                SELECT rt.id, rt.user_id, rt.device_id, rt.family_id, rt.expires_at, rt.absolute_expires_at,
                       rt.rotated_at, rt.revoked_at, rt.replaced_by, d.revoked_at AS device_revoked_at,
                       EXISTS (SELECT 1 FROM device_user du
                               WHERE du.device_id = rt.device_id AND du.user_id = rt.user_id) AS device_linked,
                       u.disabled_at
                FROM refresh_token rt
                JOIN device d ON d.id = rt.device_id
                JOIN app_user u ON u.id = rt.user_id
                WHERE rt.token_hash = ?
                FOR UPDATE OF rt""",
                rs -> new StoredToken(Sql.uuid(rs, "id"), Sql.uuid(rs, "user_id"), Sql.uuid(rs, "device_id"),
                        Sql.uuid(rs, "family_id"), Sql.instant(rs, "expires_at"),
                        Sql.instant(rs, "absolute_expires_at"), Sql.instant(rs, "rotated_at"),
                        Sql.instant(rs, "revoked_at"), Sql.uuid(rs, "replaced_by"),
                        Sql.instant(rs, "device_revoked_at"),
                        rs.getBoolean("device_linked"), Sql.instant(rs, "disabled_at")),
                SecretHash.tokenHash(raw));
    }

    /**
     * Signs an access token and stores a new refresh token. A new family (sign-in) gets
     * the absolute cap of the current role; a rotation keeps the family's cap.
     */
    private Session issue(Connection c, UUID userId, Access access, UUID deviceId, UUID familyId,
            Instant absoluteExpiresAt, Instant now, String recoveryCode) throws SQLException {
        return issue(c, UUID.randomUUID(), userId, access, deviceId, familyId, absoluteExpiresAt, now, recoveryCode);
    }

    private Session issue(Connection c, UUID tokenId, UUID userId, Access access, UUID deviceId, UUID familyId,
            Instant absoluteExpiresAt, Instant now, String recoveryCode) throws SQLException {
        // First, so a phone refused for want of a letter gets no token (the sign-in rolls back).
        // In the same transaction: a shop made before V20 gets its code at its next session reply.
        // A viewer makes no receipt and no invoice, so his sign-in takes no letter and names none: null,
        // also on a phone that has one from an owner or a salesperson, who keep it.
        List<AuthApi.Shop> lettered = switch (access.role()) {
            case OWNER, SALESPERSON -> PhoneLetters.withLetters(c, access.shops(), deviceId, now);
            case VIEWER -> access.shops();
        };
        List<AuthApi.Shop> shops = ShopCodes.withCodes(c, lettered);
        Lifetime life = Lifetime.of(access.role());
        UUID family = familyId == null ? UUID.randomUUID() : familyId;
        Instant absolute = absoluteExpiresAt == null ? now.plus(life.absolute()) : absoluteExpiresAt;
        Instant idle = now.plus(life.idle());
        Instant expires = idle.isBefore(absolute) ? idle : absolute;
        String raw = SecretHash.newToken();
        Sql.update(c, """
                INSERT INTO refresh_token (id, user_id, device_id, family_id, token_hash, created_at, expires_at,
                                           absolute_expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                tokenId, userId, deviceId, family, SecretHash.tokenHash(raw), now, expires, absolute);
        AccessTokens.Signed jwt = accessTokens.sign(userId, access.role(), access.shopIds(), deviceId);
        Boolean needsCode = switch (access.role()) {
            case OWNER, VIEWER -> recoveryCode == null && !hasRecoveryCode(c, userId);
            case SALESPERSON -> null;
        };
        String name = Sql.one(c, "SELECT name FROM app_user WHERE id = ?", rs -> rs.getString(1), userId);
        Plan plan = Plans.forUser(c, userId);
        Viewers.ProfitSwitch profit = switch (access.role()) {
            case OWNER, SALESPERSON -> null;
            case VIEWER -> Viewers.profitSwitch(c, userId);
        };
        List<String> rights = profit == null ? plan.effectiveNames(access.role())
                : plan.effectiveNamesOfViewer(profit.on());
        return new Session(jwt.token(), jwt.expiresAt().toEpochMilli(), raw, expires.toEpochMilli(),
                userId.toString(), name, access.role().claim(), rights,
                plan.sortedLimits(), plan.allowedNames(), plan.planId(), access.shopIdTexts(), shops,
                deviceId.toString(), recoveryCode, needsCode, profit == null ? null : profit.at());
    }

    // ---------------------------------------------------------------- shops, staff, devices

    /**
     * Adds a shop made on the owner's device and returns an access token that covers it. Only for a
     * sign-in that could still refresh, so a revoked device cannot stretch its access this way.
     */
    @Transactional
    public AuthApi.ShopAdded addShop(UUID ownerId, UUID deviceId, AuthApi.NewShop r) {
        UUID shopId = uuid(r.shopId(), "shopId");
        String shopName = text(r.shopName(), "shopName");
        String country = country(r.country());
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            if (!hasRole(c, ownerId, Role.OWNER)) {
                throw new AuthFailure(403, "owner_only");
            }
            // The owner's row before the device's, the same order as sign-in, so the two cannot deadlock.
            // Adding a viewer takes it too, so a viewer and a shop added at once do not miss each other.
            lockOwner(c, ownerId);
            Viewers.lockAllOf(c, ownerId);
            requireUsableDevice(c, ownerId, deviceId);
            if (Sql.one(c, """
                    SELECT 1 FROM refresh_token
                    WHERE user_id = ? AND device_id = ? AND revoked_at IS NULL AND rotated_at IS NULL
                      AND expires_at > ? LIMIT 1""", rs -> 1, ownerId, deviceId, now) == null) {
                throw new AuthFailure(401, "unauthorized");
            }
            Plan plan = lockOwnerPlan(c, ownerId, Capability.MANAGE_SHOPS);
            Long maxShops = plan.limits().get(Plan.MAX_SHOPS);
            if (maxShops != null && Sql.one(c, "SELECT count(*) FROM membership WHERE user_id = ? AND role = 'owner'",
                    rs -> rs.getLong(1), ownerId) >= maxShops) {
                LOG.infof("owner %s refused a new shop: max_shops %d reached (plan %s)", ownerId, maxShops, plan.planId());
                throw new AuthFailure(403, Plan.LIMIT_REACHED);
            }
            if (Sql.update(c, "INSERT INTO shop (id, name, country, created_at) VALUES (?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                    shopId, shopName, country, now) == 0) {
                throw new AuthFailure(409, "shop_exists");
            }
            ShopCodes.ensure(c, shopId);
            PriceLevels.createBase(c, shopId);
            Sql.update(c, "INSERT INTO membership (user_id, shop_id, role, created_at) VALUES (?, ?, 'owner', ?)",
                    ownerId, shopId, now);
            Viewers.giveShop(c, ownerId, shopId, now);
            LOG.infof("owner %s added shop %s", ownerId, shopId);
            Access access = access(c, ownerId);
            List<AuthApi.Shop> shops = ShopCodes.withCodes(c,
                    PhoneLetters.withLetters(c, access.shops(), deviceId, now));
            AccessTokens.Signed jwt = accessTokens.sign(ownerId, access.role(), access.shopIds(), deviceId);
            return new AuthApi.ShopAdded(shopId.toString(), jwt.token(), jwt.expiresAt().toEpochMilli(),
                    access.shopIdTexts(), shops);
        } catch (SQLException e) {
            throw new IllegalStateException("add shop failed", e);
        }
    }

    /**
     * Creates a salesperson for one shop with a temp PIN that must be changed at first sign-in. The
     * phone of a salesperson this owner removed brings that account back (see {@link #reinstate}).
     */
    @Transactional
    public UUID addStaff(UUID ownerId, UUID shopId, AuthApi.NewStaff r) {
        String name = text(r.name(), "name");
        String phone = phone(r.phone());
        String tempPinHash = hashOutsideTheDatabase(pin(r.tempPin(), "tempPin"));
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerOf(c, ownerId, shopId);
            Plan plan = lockOwnerPlan(c, ownerId, Capability.MANAGE_STAFF);
            Long maxStaff = plan.limits().get(Plan.MAX_SALESPERSONS);
            if (maxStaff != null && Sql.one(c, """
                    SELECT count(*) FROM membership m
                    WHERE m.role = 'salesperson' AND m.shop_id IN (
                      SELECT o.shop_id FROM membership o WHERE o.user_id = ? AND o.role = 'owner')""",
                    rs -> rs.getLong(1), ownerId) >= maxStaff) {
                LOG.infof("owner %s refused a salesperson: max_salespersons %d reached (plan %s)", ownerId, maxStaff,
                        plan.planId());
                throw new AuthFailure(403, Plan.LIMIT_REACHED);
            }
            UUID userId = UUID.randomUUID();
            boolean created = Sql.update(c, """
                    INSERT INTO app_user (id, phone, pin_hash, name, created_at, must_change_pin, role)
                    VALUES (?, ?, ?, ?, ?, true, 'salesperson') ON CONFLICT (phone) DO NOTHING""",
                    userId, phone, tempPinHash, name, now) == 1;
            if (!created) {
                userId = reinstate(c, ownerId, phone, name, tempPinHash);
            }
            Sql.update(c, "INSERT INTO membership (user_id, shop_id, role, created_at) VALUES (?, ?, 'salesperson', ?)",
                    userId, shopId, now);
            LOG.infof("owner %s %s salesperson %s (phone %s) to shop %s", ownerId, created ? "added" : "added back",
                    userId, Phones.mask(phone), shopId);
            return userId;
        } catch (SQLException e) {
            throw new IllegalStateException("add staff failed", e);
        }
    }

    /**
     * Readies the account behind a taken phone to join a shop again: only a salesperson with no shop
     * now, whom this owner removed. Anything else is 409 {@code phone_in_use}. The account keeps its
     * id, gets the new name and temp PIN, and the devices their removal blocked work again. Refresh
     * tokens revoked by the removal stay revoked.
     */
    private UUID reinstate(Connection c, UUID ownerId, String phone, String name, String tempPinHash)
            throws SQLException {
        // Locks the user row, so two adds at once cannot both bring them back.
        User user = lockUser(c, phone);
        if (user == null || Sql.one(c, """
                SELECT 1 FROM staff_removal r
                JOIN app_user u ON u.id = r.user_id AND u.role = 'salesperson'
                JOIN membership o ON o.shop_id = r.shop_id AND o.user_id = ? AND o.role = 'owner'
                WHERE r.user_id = ? AND NOT EXISTS (SELECT 1 FROM membership m WHERE m.user_id = r.user_id)""",
                rs -> 1, ownerId, user.id()) == null) {
            throw new AuthFailure(409, "phone_in_use");
        }
        // Only what this removal blocked: staff_removed at its time. A plain block made before has
        // another time and no reason; a phone the owner removed (owner_removed) stays blocked even
        // when it was first blocked by this removal.
        Sql.update(c, """
                UPDATE device d SET revoked_at = NULL, revoked_reason = NULL, revoked_by = NULL
                FROM staff_removal r JOIN device_user du ON du.user_id = r.user_id
                WHERE r.user_id = ? AND d.id = du.device_id AND d.revoked_at = r.removed_at
                  AND d.revoked_reason = 'staff_removed'""", user.id());
        Sql.update(c, "DELETE FROM staff_removal WHERE user_id = ?", user.id());
        Sql.update(c, "UPDATE app_user SET name = ? WHERE id = ?", name, user.id());
        setPinHash(c, user.id(), tempPinHash, true);
        return user.id();
    }

    /** Sets a new temp PIN for a salesperson of the shop and ends their sessions. */
    @Transactional
    public void resetStaffPin(UUID ownerId, UUID shopId, UUID userId, AuthApi.ResetPin r) {
        String tempPinHash = hashOutsideTheDatabase(pin(r.tempPin(), "tempPin"));
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerOf(c, ownerId, shopId);
            String role = Sql.one(c, "SELECT role FROM membership WHERE user_id = ? AND shop_id = ?",
                    rs -> rs.getString(1), userId, shopId);
            if (!Role.SALESPERSON.claim().equals(role)) {
                throw new AuthFailure(404, "not_found");
            }
            setPinHash(c, userId, tempPinHash, true);
            revokeUserTokens(c, userId, now);
            AuthAudit.history(c, AuthAudit.STAFF_PIN_RESET, userId, null, now);
            LOG.infof("owner %s reset the PIN of salesperson %s", ownerId, userId);
        } catch (SQLException e) {
            throw new IllegalStateException("reset pin failed", e);
        }
    }

    /**
     * The owner and the salespersons of one shop, owner first, each with the devices they signed in
     * on. A viewer is not staff and not listed: an older app does not know the role.
     */
    @Transactional
    public List<AuthApi.Staff> staff(UUID ownerId, UUID shopId) {
        try (Connection c = dataSource.getConnection()) {
            requireOwnerOf(c, ownerId, shopId);
            record Row(AuthApi.Staff staff, AuthApi.StaffDevice device) {
            }
            List<Row> rows = Sql.list(c, """
                    SELECT u.id, u.name, u.phone, m.role,
                           d.id AS device_id, d.name AS device_name, d.last_seen_at, d.revoked_at
                    FROM membership m
                    JOIN app_user u ON u.id = m.user_id
                    LEFT JOIN device_user du ON du.user_id = u.id
                    LEFT JOIN device d ON d.id = du.device_id
                    WHERE m.shop_id = ? AND m.role IN ('owner', 'salesperson')
                    ORDER BY m.role, u.name, u.id, du.last_login_at DESC""",
                    rs -> new Row(new AuthApi.Staff(rs.getString("id"), rs.getString("name"), rs.getString("phone"),
                            rs.getString("role"), new ArrayList<>()),
                            rs.getString("device_id") == null ? null
                                    : new AuthApi.StaffDevice(rs.getString("device_id"), rs.getString("device_name"),
                                            ms(Sql.instant(rs, "last_seen_at")), ms(Sql.instant(rs, "revoked_at")))),
                    shopId);
            List<AuthApi.Staff> out = new ArrayList<>();
            for (Row r : rows) {
                if (out.isEmpty() || !out.get(out.size() - 1).userId().equals(r.staff().userId())) {
                    out.add(r.staff());
                }
                if (r.device() != null) {
                    out.get(out.size() - 1).devices().add(r.device());
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("list staff failed", e);
        }
    }

    /**
     * Takes a salesperson off the shop: membership, refresh tokens and devices end at once, and sync
     * refuses their access token. Their records stay. A device someone else also signed in on is not
     * blocked, only unlinked from them.
     */
    @Transactional
    public void removeStaff(UUID ownerId, UUID shopId, UUID userId) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwnerOf(c, ownerId, shopId);
            // Same lock as sign-in (checkPin), so a sign-in cannot slip in while we remove them.
            Sql.one(c, "SELECT 1 FROM app_user WHERE id = ? FOR UPDATE", rs -> 1, userId);
            if (Sql.update(c, "DELETE FROM membership WHERE user_id = ? AND shop_id = ? AND role = 'salesperson'",
                    userId, shopId) == 0) {
                throw new AuthFailure(404, "not_found");
            }
            // Remembers who removed them, so that owner can add them again (reinstate).
            Sql.update(c, """
                    INSERT INTO staff_removal (user_id, shop_id, removed_at) VALUES (?, ?, ?)
                    ON CONFLICT (user_id) DO UPDATE SET shop_id = EXCLUDED.shop_id, removed_at = EXCLUDED.removed_at""",
                    userId, shopId, now);
            revokeUserTokens(c, userId, now);
            // Off every shared phone's seller list (flagged, so their earlier sales still sync);
            // added again, they start with no seller PIN.
            Sql.update(c, SharedPhones.FLAG_REMOVED + "seller_user_id = ?", now, now, userId);
            List<UUID> devices = Sql.list(c, """
                    SELECT d.id FROM device d JOIN device_user du ON du.device_id = d.id
                    WHERE du.user_id = ? ORDER BY d.id FOR UPDATE OF d""", rs -> Sql.uuid(rs, "id"), userId);
            for (UUID deviceId : devices) {
                boolean shared = Sql.one(c, "SELECT 1 FROM device_user WHERE device_id = ? AND user_id <> ? LIMIT 1",
                        rs -> 1, deviceId, userId) != null;
                if (shared) {
                    Sql.update(c, "DELETE FROM device_user WHERE device_id = ? AND user_id = ?", deviceId, userId);
                } else {
                    Sql.update(c, """
                            UPDATE device SET revoked_at = ?, revoked_reason = 'staff_removed', revoked_by = ?
                            WHERE id = ? AND revoked_at IS NULL""", now, ownerId, deviceId);
                }
            }
            LOG.infof("owner %s removed salesperson %s from shop %s (%d devices)", ownerId, userId, shopId,
                    devices.size());
        } catch (SQLException e) {
            throw new IllegalStateException("remove staff failed", e);
        }
    }

    /** Moves a salesperson to another shop of the same owner. They stay signed in; sync to the old shop ends at once. */
    @Transactional
    public void moveStaff(UUID ownerId, UUID shopId, UUID userId, AuthApi.MoveStaff r) {
        UUID toShopId = uuid(r.toShopId(), "toShopId");
        if (toShopId.equals(shopId)) {
            throw AuthFailure.invalid("toShopId");
        }
        try (Connection c = dataSource.getConnection()) {
            requireOwnerOf(c, ownerId, shopId);
            requireOwnerOf(c, ownerId, toShopId);
            if (Sql.update(c, """
                    UPDATE membership SET shop_id = ? WHERE user_id = ? AND shop_id = ? AND role = 'salesperson'""",
                    toShopId, userId, shopId) == 0) {
                throw new AuthFailure(404, "not_found");
            }
            // A seller list belongs to one shop's phones (flagged, so their earlier sales still sync).
            Instant now = clock.now();
            Sql.update(c, SharedPhones.FLAG_REMOVED + "seller_user_id = ? AND shop_id = ?", now, now, userId, shopId);
            LOG.infof("owner %s moved salesperson %s from shop %s to shop %s", ownerId, userId, shopId, toShopId);
        } catch (SQLException e) {
            throw new IllegalStateException("move staff failed", e);
        }
    }

    /**
     * Devices on which a user of one of the owner's shops (the owner included) signed in.
     * Each lists only those users, never users of other shops who share the device, and names the
     * one of them who signed in last as {@code signedInUserId}. A phone the owner removed
     * ({@link #removeDevice}) is left out for good; a blocked one shows with {@code revokedAt}.
     *
     * <p>Unless {@code includeOld}, a phone not seen for {@link #OLD_DEVICE} is left out too, except
     * the caller's own and one where a user of the owner's shops still has a live sign-in. Only the
     * list changes: nothing is deleted, and revoke and remove still work on a phone that is not shown.
     */
    @Transactional
    public List<AuthApi.Device> devices(UUID ownerId, UUID callerDeviceId, boolean includeOld) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            if (!hasRole(c, ownerId, Role.OWNER)) {
                throw new AuthFailure(403, "owner_only");
            }
            record Row(AuthApi.Device device, AuthApi.DeviceUser user) {
            }
            List<Row> rows = Sql.list(c, """
                    SELECT d.id, d.name, d.registered_at, d.last_seen_at, d.revoked_at,
                           EXISTS (SELECT 1 FROM device_shop ds WHERE ds.device_id = d.id AND ds.shared
                                   AND ds.shop_id IN (""" + OWNERS_SHOPS + """
                           )) AS shared,
                           (SELECT count(*) FROM device_sellers s
                            JOIN membership sm ON sm.user_id = s.seller_user_id AND sm.shop_id = s.shop_id
                                              AND sm.role = 'salesperson'
                            WHERE s.device_id = d.id AND s.removed_at IS NULL AND s.shop_id IN (""" + OWNERS_SHOPS + """
                           )) AS seller_count,
                           du.user_id, u.name AS user_name, du.last_login_at, u.role
                    FROM device d
                    JOIN device_user du ON du.device_id = d.id
                    JOIN app_user u ON u.id = du.user_id
                    WHERE du.user_id IN (""" + OWNERS_SHOP_USERS + """
                    )
                      AND d.revoked_reason IS DISTINCT FROM 'owner_removed'
                      AND (? OR d.id = ? OR d.last_seen_at IS NULL OR d.last_seen_at >= ?
                           OR EXISTS (SELECT 1 FROM refresh_token rt
                                      WHERE rt.device_id = d.id AND rt.revoked_at IS NULL AND rt.rotated_at IS NULL
                                        AND rt.expires_at > ? AND rt.absolute_expires_at > ?
                                        AND rt.user_id IN (""" + OWNERS_SHOP_USERS + """
                      )))
                    ORDER BY d.registered_at, d.id, du.last_login_at DESC, du.user_id""",
                    rs -> new Row(new AuthApi.Device(rs.getString("id"), rs.getString("name"),
                            Sql.instant(rs, "registered_at").toEpochMilli(), ms(Sql.instant(rs, "last_seen_at")),
                            ms(Sql.instant(rs, "revoked_at")), rs.getBoolean("shared"), rs.getInt("seller_count"),
                            // A device's first row is its latest sign-in among the owner's shops' users.
                            rs.getString("user_id"), new ArrayList<>()),
                            new AuthApi.DeviceUser(rs.getString("user_id"), rs.getString("user_name"),
                                    rs.getString("role"), Sql.instant(rs, "last_login_at").toEpochMilli())),
                    ownerId, ownerId, ownerId,
                    includeOld, callerDeviceId, now.minus(OLD_DEVICE), now, now, ownerId);
            List<AuthApi.Device> out = new ArrayList<>();
            for (Row r : rows) {
                if (out.isEmpty() || !out.get(out.size() - 1).id().equals(r.device().id())) {
                    out.add(r.device());
                }
                out.get(out.size() - 1).users().add(r.user());
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("list devices failed", e);
        }
    }

    /**
     * Ends the sessions of the owner's shops' users on a device: their refresh tokens on it stop at
     * once, their access tokens within {@link AccessTokens#TTL}. Users of other shops keep theirs.
     * The device itself is blocked only when every user linked to it belongs to the owner's shops.
     * The owner must see the device ({@link #devices}).
     */
    @Transactional
    public AuthApi.DeviceRevoke revokeDevice(UUID ownerId, UUID deviceId) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            if (!hasRole(c, ownerId, Role.OWNER)) {
                throw new AuthFailure(403, "owner_only");
            }
            // Same lock as sign-in (attachDevice), so no user is linked while we decide.
            Sql.one(c, "SELECT 1 FROM device WHERE id = ? FOR UPDATE", rs -> 1, deviceId);
            record Linked(UUID userId, boolean ours) {
            }
            List<Linked> linked = Sql.list(c, "SELECT du.user_id, du.user_id IN (" + OWNERS_SHOP_USERS
                    + ") AS ours FROM device_user du WHERE du.device_id = ? ORDER BY du.user_id",
                    rs -> new Linked(rs.getObject("user_id", UUID.class), rs.getBoolean("ours")),
                    ownerId, deviceId);
            List<UUID> ours = linked.stream().filter(Linked::ours).map(Linked::userId).toList();
            if (ours.isEmpty()) {
                throw new AuthFailure(404, "not_found");
            }
            boolean block = ours.size() == linked.size();
            boolean blockedNow = block && Sql.update(c,
                    "UPDATE device SET revoked_at = ?, revoked_by = ? WHERE id = ? AND revoked_at IS NULL",
                    now, ownerId, deviceId) == 1;
            int n = 0;
            for (UUID userId : ours) {
                int ended = Sql.update(c, """
                        UPDATE refresh_token SET revoked_at = ?
                        WHERE device_id = ? AND user_id = ? AND revoked_at IS NULL""", now, deviceId, userId);
                n += ended;
                if (blockedNow || ended > 0) {
                    Viewers.phoneTakenAway(c, ownerId, userId, Viewers.Act.PHONE_BLOCKED, now);
                }
            }
            LOG.infof("owner %s revoked device %s for %d users (%d live tokens, device blocked: %s)",
                    ownerId, deviceId, ours.size(), n, block);
            return new AuthApi.DeviceRevoke(ours.stream().map(UUID::toString).toList(), block);
        } catch (SQLException e) {
            throw new IllegalStateException("revoke device failed", e);
        }
    }

    /**
     * Removes a phone for good (owner decision, 6 Dec 2026, option C): the revoke above, plus the
     * phone is blocked as {@code owner_removed} (adding a salesperson back never unblocks it, and it
     * leaves {@link #devices}), its seller rows in the owner's shops are flagged (never deleted:
     * {@code soldBy} history and the foreign keys need them) and it is no longer shared there.
     *
     * <p>The phone must be the owner's: someone of the owner's shops signed in on it (a salesperson
     * the owner removed counts too). When anyone else is also linked to it, it is 409
     * {@code device_in_other_shops} and nothing changes: tokens of other owners' users are never
     * touched here (a plain revoke still ends this owner's users' sessions on it). Idempotent. No
     * plan check: taking access away is never refused for plan reasons.
     */
    @Transactional
    public void removeDevice(UUID ownerId, UUID deviceId) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            if (!hasRole(c, ownerId, Role.OWNER)) {
                throw new AuthFailure(403, "owner_only");
            }
            // Same lock as sign-in (attachDevice), so no user is linked while we decide.
            Sql.one(c, "SELECT 1 FROM device WHERE id = ? FOR UPDATE", rs -> 1, deviceId);
            record Linked(UUID userId, boolean ours) {
            }
            List<Linked> linked = Sql.list(c, "SELECT du.user_id, du.user_id IN (" + OWNERS_SHOP_USERS
                    + ") OR du.user_id IN (SELECT r.user_id FROM staff_removal r WHERE r.shop_id IN ("
                    + OWNERS_SHOPS + ")) AS ours FROM device_user du WHERE du.device_id = ? ORDER BY du.user_id",
                    rs -> new Linked(rs.getObject("user_id", UUID.class), rs.getBoolean("ours")),
                    ownerId, ownerId, deviceId);
            List<UUID> ours = linked.stream().filter(Linked::ours).map(Linked::userId).toList();
            if (ours.isEmpty()) {
                throw new AuthFailure(404, "not_found");
            }
            if (ours.size() != linked.size()) {
                LOG.infof("owner %s may not remove device %s: %d users of other shops are on it", ownerId,
                        deviceId, linked.size() - ours.size());
                throw new AuthFailure(409, "device_in_other_shops");
            }
            // Keeps the time of an earlier block; the reason now says the owner removed it. Not again when
            // it says so already: a second call changes nothing.
            boolean removedNow = Sql.update(c, """
                    UPDATE device SET revoked_at = COALESCE(revoked_at, ?), revoked_by = COALESCE(revoked_by, ?),
                           revoked_reason = 'owner_removed'
                    WHERE id = ? AND revoked_reason IS DISTINCT FROM 'owner_removed'""", now, ownerId, deviceId) == 1;
            int tokens = 0;
            for (UUID userId : ours) {
                tokens += Sql.update(c, """
                        UPDATE refresh_token SET revoked_at = ?
                        WHERE device_id = ? AND user_id = ? AND revoked_at IS NULL""", now, deviceId, userId);
                if (removedNow) {
                    Viewers.phoneTakenAway(c, ownerId, userId, Viewers.Act.PHONE_REMOVED, now);
                }
            }
            int sellers = Sql.update(c, SharedPhones.FLAG_REMOVED + "device_id = ? AND shop_id IN (" + OWNERS_SHOPS
                    + ")", now, now, deviceId, ownerId);
            Sql.update(c, "UPDATE device_shop SET shared = false, updated_at = ? WHERE device_id = ? AND shared"
                    + " AND shop_id IN (" + OWNERS_SHOPS + ")", now, deviceId, ownerId);
            LOG.infof("owner %s removed device %s (%d users, %d live tokens, %d seller rows flagged)",
                    ownerId, deviceId, ours.size(), tokens, sellers);
        } catch (SQLException e) {
            throw new IllegalStateException("remove device failed", e);
        }
    }

    /** The shops the given owner owns. One parameter. */
    private static final String OWNERS_SHOPS = """
            SELECT o.shop_id FROM membership o WHERE o.user_id = ? AND o.role = 'owner'""";

    /** Users with a membership in a shop the given owner owns (the owner included). One parameter. */
    private static final String OWNERS_SHOP_USERS = """
            SELECT m.user_id FROM membership m
            WHERE m.shop_id IN (SELECT o.shop_id FROM membership o WHERE o.user_id = ? AND o.role = 'owner')""";

    // ---------------------------------------------------------------- building blocks

    /** The user behind {@code phone} if {@code pin} is right; otherwise the generic 401. */
    private User checkPin(Connection c, String phone, String pin, UUID deviceId, Instant now) throws SQLException {
        User user = lockUser(c, phone);
        if (user == null) {
            SecretHash.burn(pin);
            throw AuthFailure.invalidCredentials();
        }
        // An expired temp PIN is a wrong PIN: the same hash work, answer and count.
        boolean ok = SecretHash.matches(pin, user.pinHash()) && !user.tempPinExpired(now);
        if (!usable(user, now) || !ok) {
            failed(c, user, AuthAudit.SIGN_IN_FAILED, deviceId, now);
            throw AuthFailure.invalidCredentials();
        }
        succeeded(c, user);
        return user;
    }

    /**
     * 403 {@code app_update_required} for a viewer whose app does not name the role in
     * {@code knownRoles}: an app from before the role would show him another person's screens. Nobody
     * else is asked. Call it only once the PIN is right, and before anything is changed.
     */
    private static void requireAppKnowsRole(Role role, List<String> knownRoles) {
        boolean known = switch (role) {
            case OWNER, SALESPERSON -> true;
            case VIEWER -> knownRoles != null && knownRoles.contains(Role.VIEWER.claim());
        };
        if (!known) {
            throw AuthFailure.appUpdateRequired();
        }
    }

    /** Locks the user row, so attempts on one user are counted one at a time. */
    static User lockUser(Connection c, String phone) throws SQLException {
        return Sql.one(c, """
                SELECT id, phone, pin_hash, must_change_pin, temp_pin_expires_at, locked_until, disabled_at
                FROM app_user WHERE phone = ? FOR UPDATE""",
                rs -> new User(Sql.uuid(rs, "id"), rs.getString("phone"), rs.getString("pin_hash"),
                        rs.getBoolean("must_change_pin"), Sql.instant(rs, "temp_pin_expires_at"),
                        Sql.instant(rs, "locked_until"), Sql.instant(rs, "disabled_at")),
                phone);
    }

    /** Not disabled and not locked. */
    private static boolean usable(User user, Instant now) {
        return user.disabledAt() == null && (user.lockedUntil() == null || !now.isBefore(user.lockedUntil()));
    }

    /**
     * Counts a wrong PIN or code. The {@value #MAX_FAILED}th locks the user for
     * {@link #LOCK} and starts the count again; attempts while locked do not count
     * (so they cannot stretch the lock) and leave no history row. {@code kind} says what was wrong:
     * {@link AuthAudit#SIGN_IN_FAILED} or {@link AuthAudit#RECOVERY_FAILED}.
     */
    private static void failed(Connection c, User user, String kind, UUID deviceId, Instant now) throws SQLException {
        if (user.lockedUntil() != null && now.isBefore(user.lockedUntil())) {
            return;
        }
        Integer locked = Sql.one(c, """
                UPDATE app_user SET
                  locked_until = CASE WHEN failed_attempts + 1 >= ? THEN ? ELSE NULL END,
                  failed_attempts = CASE WHEN failed_attempts + 1 >= ? THEN 0 ELSE failed_attempts + 1 END
                WHERE id = ?
                RETURNING CASE WHEN locked_until IS NULL THEN 0 ELSE 1 END""",
                rs -> rs.getInt(1), MAX_FAILED, now.plus(LOCK), MAX_FAILED, user.id());
        AuthAudit.history(c, kind, user.id(), deviceId, now);
        if (locked != null && locked == 1) {
            AuthAudit.history(c, AuthAudit.SIGN_IN_LOCKED, user.id(), deviceId, now);
            LOG.warnf("user %s locked for %s after %d wrong attempts", user.id(), LOCK, MAX_FAILED);
        } else {
            LOG.infof("failed sign-in for user %s", user.id());
        }
    }

    private static void succeeded(Connection c, User user) throws SQLException {
        Sql.update(c, "UPDATE app_user SET failed_attempts = 0, locked_until = NULL WHERE id = ?", user.id());
    }

    /**
     * Role and shops of a user who proved who they are. A user with no shop is 403
     * {@code removed_from_shop} when an owner removed them, else 401 {@code invalid_credentials}.
     * Never call it before the PIN or code is checked: it would tell which numbers were removed.
     */
    private Access access(Connection c, UUID userId) throws SQLException {
        Access a = accessOrNull(c, userId);
        if (a == null) {
            AuthFailure removal = AccessReasons.removal(c, userId);
            if (removal != null) {
                LOG.infof("sign-in refused for user %s: removed from their shop", userId);
                throw removal;
            }
            throw AuthFailure.invalidCredentials();
        }
        return a;
    }

    /**
     * The answer to a stored refresh token that cannot be used: {@code removed_from_shop} when an
     * owner removed the user, {@code device_revoked} when the phone is blocked, else
     * {@code invalid_refresh}. Read every time, so the phone hears it on every later try.
     */
    private static AuthFailure refreshRefusal(Connection c, StoredToken t) throws SQLException {
        AuthFailure removal = AccessReasons.removal(c, t.userId());
        if (removal != null) {
            return removal;
        }
        if (t.deviceRevokedAt() != null) {
            return AccessReasons.phoneBlocked(c, t.userId(), t.deviceId());
        }
        return AuthFailure.invalidRefresh();
    }

    /**
     * Role and shops from memberships (an account has one role, V7). Null when the user has no
     * shop. A shop's name is the synced one, so a rename on a phone shows.
     */
    private static Access accessOrNull(Connection c, UUID userId) throws SQLException {
        List<AuthApi.Shop> shops = Sql.list(c, """
                SELECT s.id::text AS id, m.role,
                       COALESCE(NULLIF((SELECT t.data->>'name' FROM thing t
                                        WHERE t.shop_id = s.id AND t.id = s.id AND t.kind = 'shop'), ''), s.name) AS name
                FROM membership m JOIN shop s ON s.id = m.shop_id
                WHERE m.user_id = ? ORDER BY s.id""",
                rs -> new AuthApi.Shop(rs.getString("id"), rs.getString("name"), rs.getString("role"), null, null),
                userId);
        return shops.isEmpty() ? null
                : new Access(Role.fromClaim(shops.get(0).role()).orElseThrow(), shops);
    }

    static boolean hasRole(Connection c, UUID userId, Role role) throws SQLException {
        return Sql.one(c, "SELECT 1 FROM membership WHERE user_id = ? AND role = ? LIMIT 1", rs -> 1,
                userId, role.claim()) != null;
    }

    /** Holds the owner's row until the transaction ends: what changes the account's shops and people waits its turn. */
    static void lockOwner(Connection c, UUID ownerId) throws SQLException {
        Sql.one(c, "SELECT 1 FROM app_user WHERE id = ? FOR UPDATE", rs -> 1, ownerId);
    }

    /**
     * The owner's plan, after locking the owner's row so that two adds at once are counted one
     * after the other. 403 {@code not_in_plan} if the plan does not allow {@code needed}.
     */
    static Plan lockOwnerPlan(Connection c, UUID ownerId, Capability needed) throws SQLException {
        lockOwner(c, ownerId);
        return requireInPlan(c, ownerId, needed);
    }

    /** The owner's plan; 403 {@code not_in_plan} if it does not allow {@code needed}. */
    static Plan requireInPlan(Connection c, UUID ownerId, Capability needed) throws SQLException {
        Plan plan = Plans.forUser(c, ownerId);
        if (!plan.allows(Set.of(needed))) {
            LOG.infof("owner %s refused %s: not in plan %s", ownerId, needed.wireName(), plan.planId());
            throw new AuthFailure(403, Plan.NOT_IN_PLAN);
        }
        return plan;
    }

    static void requireOwnerOf(Connection c, UUID ownerId, UUID shopId) throws SQLException {
        if (Sql.one(c, "SELECT 1 FROM membership WHERE user_id = ? AND shop_id = ? AND role = 'owner'", rs -> 1,
                ownerId, shopId) == null) {
            throw new AuthFailure(403, "owner_only");
        }
    }

    /**
     * Registers the device on its first sign-in, or refreshes its name, and records that
     * this user signed in on it. Several users may share a device (a shop's till phone);
     * a revoked device cannot sign in again, for anyone.
     */
    private static void attachDevice(Connection c, UUID userId, UUID deviceId, String name, Instant now)
            throws SQLException {
        if (Sql.update(c, """
                INSERT INTO device (id, name, registered_at, last_seen_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (id) DO NOTHING""", deviceId, name, now, now) == 1) {
            LOG.infof("registered device %s for user %s", deviceId, userId);
        } else {
            requireUsableDevice(c, userId, deviceId);
            Sql.update(c, "UPDATE device SET name = ?, last_seen_at = ? WHERE id = ?", name, now, deviceId);
        }
        Sql.update(c, """
                INSERT INTO device_user (device_id, user_id, last_login_at) VALUES (?, ?, ?)
                ON CONFLICT (device_id, user_id) DO UPDATE SET last_login_at = EXCLUDED.last_login_at""",
                deviceId, userId, now);
    }

    /**
     * 403 {@code device_revoked} if the device is blocked. Called before a sign-in writes anything
     * it should not keep on failure (the services do not roll back on {@link AuthFailure}): a new
     * user and shop, a new PIN, ended sessions or a used recovery code. Locks the device row, so a
     * revoke cannot slip in before {@link #attachDevice}. {@code provenUserId}: who proved who they are,
     * so a viewer can hear who blocked it; null at a registration, where nobody did.
     */
    private static void requireUsableDevice(Connection c, UUID provenUserId, UUID deviceId) throws SQLException {
        if (Boolean.TRUE.equals(Sql.one(c, "SELECT revoked_at IS NOT NULL FROM device WHERE id = ? FOR UPDATE",
                rs -> rs.getBoolean(1), deviceId))) {
            throw provenUserId == null ? AuthFailure.deviceRevoked()
                    : AccessReasons.phoneBlocked(c, provenUserId, deviceId);
        }
    }

    /** Hashes a PIN under a {@link HashGate} permit, before the caller takes a database connection. */
    String hashOutsideTheDatabase(String pin) {
        try (HashGate.Permit permit = hashes.enter()) {
            return SecretHash.hash(pin);
        }
    }

    /** Sets a PIN with no expiry (this ends the expiry of a temp PIN from support) and clears the lock. */
    static void setPinHash(Connection c, UUID userId, String pinHash, boolean mustChange) throws SQLException {
        Sql.update(c, """
                UPDATE app_user SET pin_hash = ?, must_change_pin = ?, temp_pin_expires_at = NULL,
                                    failed_attempts = 0, locked_until = NULL
                WHERE id = ?""", pinHash, mustChange, userId);
    }

    static void revokeUserTokens(Connection c, UUID userId, Instant now) throws SQLException {
        Sql.update(c, "UPDATE refresh_token SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL", now, userId);
    }

    /** A new recovery code and its hash, made before a database connection is taken. */
    private record NewCode(String code, String hash) {
        static NewCode make() {
            String code = RecoveryCodes.generate();
            return new NewCode(code, SecretHash.hash(RecoveryCodes.normalise(code)));
        }
    }

    /** Whether the user has a recovery code that was not used or cancelled. */
    private static boolean hasRecoveryCode(Connection c, UUID userId) throws SQLException {
        return Sql.one(c, "SELECT 1 FROM recovery_code WHERE user_id = ? AND used_at IS NULL", rs -> 1, userId) != null;
    }

    /** The code the user has, if any, stops working; returns how many that were (0 or 1). */
    static int cancelRecoveryCode(Connection c, UUID userId, Instant now) throws SQLException {
        return Sql.update(c, "UPDATE recovery_code SET used_at = ? WHERE user_id = ? AND used_at IS NULL", now, userId);
    }

    private static void storeRecoveryCode(Connection c, UUID userId, NewCode code, Instant now) throws SQLException {
        Sql.update(c, "INSERT INTO recovery_code (user_id, code_hash, created_at) VALUES (?, ?, ?)",
                userId, code.hash(), now);
    }

    static Long ms(Instant t) {
        return t == null ? null : t.toEpochMilli();
    }

    // ---------------------------------------------------------------- input checks

    static String phone(String raw) {
        String p = Phones.normalise(raw);
        if (p == null) {
            throw AuthFailure.invalid("phone");
        }
        return p;
    }

    static String pin(String raw, String field) {
        if (raw == null || !PIN.matcher(raw).matches()) {
            throw AuthFailure.invalid(field);
        }
        return raw;
    }

    /** A PIN the person chooses now: 6 digits and not an easy guess ({@link WeakPins}). */
    static String chosenPin(String raw, String field) {
        String pin = pin(raw, field);
        if (WeakPins.isWeak(pin)) {
            throw new AuthFailure(400, WeakPins.CODE);
        }
        return pin;
    }

    static String text(String raw, String field) {
        // U+0000 cannot be stored in PostgreSQL text: it would be a 500, so it is a 400 (audit S-16).
        if (raw == null || raw.isBlank() || raw.length() > MAX_TEXT || raw.indexOf('\0') >= 0) {
            throw AuthFailure.invalid(field);
        }
        return raw.strip();
    }

    static UUID uuid(String raw, String field) {
        try {
            return UUID.fromString(raw == null ? "" : raw);
        } catch (IllegalArgumentException e) {
            throw AuthFailure.invalid(field);
        }
    }

    /** Like {@link #uuid}, but only the full 36-character form ({@code UUID.fromString} also takes "1-1-1-1-1"). */
    static UUID canonicalUuid(String raw, String field) {
        UUID id = uuid(raw, field);
        if (!id.toString().equalsIgnoreCase(raw)) {
            throw AuthFailure.invalid(field);
        }
        return id;
    }

    static String country(String raw) {
        String s = raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT);
        if (!COUNTRY.matcher(s).matches()) {
            throw AuthFailure.invalid("country");
        }
        return s;
    }
}
