package com.storekeeper.api.auth;

import com.storekeeper.api.access.Role;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The support reset: an owner who lost both the PIN and the recovery code gets a random temp PIN
 * that works for {@link #TEMP_PIN_LIFE}. Run by {@link SupportResetCommand}, never by the server:
 * no endpoint leads here. The procedure is in {@code docs/auth.md}.
 *
 * <p>The temp PIN is shown once, by {@link #run}. Never print or log a hash, a code, a token or
 * more than the last three digits of the phone number.
 */
final class SupportReset {

    /** How long a temp PIN from support works. */
    static final Duration TEMP_PIN_LIFE = Duration.ofHours(24);

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Why there is no reset; the message is safe to show. */
    static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    /** The account the support person is about to reset: what they may see of it. */
    record Account(UUID userId, String shopName, String lastDigits) {
    }

    private SupportReset() {
    }

    /**
     * The whole conversation. {@code ask} shows a question and returns the typed line (null at the
     * end of input), {@code print} shows a line. True when a PIN was reset; a dry run never does.
     */
    static boolean run(Connection c, boolean dryRun, Function<String, String> ask, Consumer<String> print)
            throws SQLException {
        try {
            Account account = find(c, ask.apply("Phone number of the account: "));
            print.accept("Shop: " + account.shopName());
            print.accept("Phone number ends in: " + account.lastDigits());
            if (dryRun) {
                print.accept("DRY RUN: nothing was changed. A real run would:");
                print.accept("- set a random temporary PIN that works for " + TEMP_PIN_LIFE.toHours() + " hours");
                print.accept("- end every sign-in of this owner");
                print.accept("- cancel the owner's recovery code, if there is one");
                print.accept("- clear the wrong tries and the lock");
                print.accept("- write one row in the sign-in history");
                return false;
            }
            String answer = ask.apply("Type yes to reset the PIN of this account: ");
            if (answer == null || !answer.strip().equals("yes")) {
                print.accept("Stopped. Nothing was changed.");
                return false;
            }
            // The database's clock: the one on the support person's computer may be wrong.
            Instant now = Sql.one(c, "SELECT now() AS now", rs -> Sql.instant(rs, "now"));
            String tempPin = reset(c, account.userId(), now);
            print.accept("Done. Temporary PIN (shown once): " + tempPin);
            print.accept("It works for " + TEMP_PIN_LIFE.toHours() + " hours. Tell it to the owner by voice, once.");
            return true;
        } catch (Refused e) {
            print.accept(e.getMessage() + " Nothing was changed.");
            return false;
        }
    }

    /** The owner account behind a typed number; refused when there is none that support may reset. */
    static Account find(Connection c, String typedPhone) throws SQLException, Refused {
        String phone = Phones.normalise(typedPhone);
        if (phone == null) {
            throw new Refused("That is not a phone number.");
        }
        UUID userId = Sql.one(c, "SELECT id FROM app_user WHERE phone = ?", rs -> Sql.uuid(rs, "id"), phone);
        if (userId == null) {
            throw new Refused("No account has that number.");
        }
        requireResettable(c, userId);
        // The name the phones synced, as in a session reply.
        String shopName = Sql.one(c, """
                SELECT COALESCE(NULLIF((SELECT t.data->>'name' FROM thing t
                                        WHERE t.shop_id = s.id AND t.id = s.id AND t.kind = 'shop'), ''), s.name) AS name
                FROM shop s WHERE s.id = ?""", rs -> rs.getString("name"), AuthAudit.firstOwnedShop(c, userId));
        // The merchant typed the name: no control characters reach the support person's terminal.
        return new Account(userId, shopName == null ? "(none)" : shopName.replaceAll("\\p{Cntrl}", " "),
                phone.substring(phone.length() - 3));
    }

    /**
     * Resets the PIN in one transaction and returns the temp PIN; on any failure nothing is kept.
     * The account is checked again under its lock, the one sign-in takes, so no sign-in slips in.
     */
    static String reset(Connection c, UUID userId, Instant now) throws SQLException, Refused {
        String tempPin = randomPin();
        String hash = SecretHash.hash(tempPin); // slow, so before the row is locked
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        boolean done = false;
        try {
            Sql.one(c, "SELECT 1 FROM app_user WHERE id = ? FOR UPDATE", rs -> 1, userId);
            requireResettable(c, userId);
            AuthService.setPinHash(c, userId, hash, true); // clears the wrong tries and the lock too
            Sql.update(c, "UPDATE app_user SET temp_pin_expires_at = ? WHERE id = ?", now.plus(TEMP_PIN_LIFE), userId);
            AuthService.revokeUserTokens(c, userId, now);
            Sql.update(c, "UPDATE recovery_code SET used_at = ? WHERE user_id = ? AND used_at IS NULL", now, userId);
            AuthAudit.record(c, AuthAudit.SUPPORT_PIN_RESET, AuthAudit.firstOwnedShop(c, userId), userId, null, now);
            c.commit();
            done = true;
            return tempPin;
        } finally {
            if (!done) {
                c.rollback();
            }
            c.setAutoCommit(autoCommit);
        }
    }

    /** Only an owner's account that is not disabled. */
    private static void requireResettable(Connection c, UUID userId) throws SQLException, Refused {
        record State(String role, boolean disabled) {
        }
        State s = Sql.one(c, "SELECT role, disabled_at IS NOT NULL AS disabled FROM app_user WHERE id = ?",
                rs -> new State(rs.getString("role"), rs.getBoolean("disabled")), userId);
        if (s == null) {
            throw new Refused("No account has that number.");
        }
        String refusal = switch (Role.fromClaim(s.role()).orElseThrow()) {
            case OWNER -> null;
            case SALESPERSON -> "That number belongs to a salesperson. Their shop owner resets their PIN in the app.";
            case VIEWER -> "That number belongs to a view-only owner. Support resets only the PIN of the owner"
                    + " who runs the shop.";
        };
        if (refusal != null) {
            throw new Refused(refusal);
        }
        if (s.disabled()) {
            throw new Refused("That account is disabled.");
        }
    }

    /** Six random digits that also pass the check of a chosen PIN. */
    static String randomPin() {
        String pin;
        do {
            pin = String.format(java.util.Locale.ROOT, "%06d",RANDOM.nextInt(1_000_000));
        } while (WeakPins.isWeak(pin));
        return pin;
    }
}
