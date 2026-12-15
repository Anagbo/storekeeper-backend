package com.storekeeper.api.auth;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.random.RandomGenerator;
import org.jboss.logging.Logger;

/**
 * The shop's 4-character code for its receipt numbers ("{code}-{letter}-{number}",
 * rules_global.receipt_identity). Given by the server, unique across all shops by the database
 * ({@code shop_code_key}, V20), and never changed once given. A shop gets it when it is created;
 * an older shop without one gets it at its next session reply.
 *
 * <p>Race safe: the code is set with {@code UPDATE ... WHERE code IS NULL}. Two sign-ins of the
 * same shop at once queue on the shop row's lock; the second one's update then finds a code and
 * changes nothing, and it reads the first one's code. A code another shop holds (or is taking
 * in a transaction not yet committed) fails the unique index after waiting for it; that update is
 * undone to a savepoint and a new random code is tried, up to {@link #MAX_TRIES} times.
 *
 * <p>The code is never logged.
 */
final class ShopCodes {

    private static final Logger LOG = Logger.getLogger(ShopCodes.class);

    /** Letters without I and O, digits 2 to 9: the app's alphabet. */
    static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    static final int LENGTH = 4;

    /** Random codes tried before giving up. */
    static final int MAX_TRIES = 20;

    private static final String UNIQUE_VIOLATION = "23505";

    private static final RandomGenerator RNG = new SecureRandom();

    private ShopCodes() {
    }

    /** A random code: {@link #LENGTH} symbols of {@link #ALPHABET}. */
    static String random(RandomGenerator rng) {
        char[] code = new char[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            code[i] = ALPHABET.charAt(rng.nextInt(ALPHABET.length()));
        }
        return new String(code);
    }

    /** {@code shops} with each shop's code, given now where it has none (in the order given: by shop id). */
    static List<AuthApi.Shop> withCodes(Connection c, List<AuthApi.Shop> shops) throws SQLException {
        List<AuthApi.Shop> out = new ArrayList<>(shops.size());
        for (AuthApi.Shop s : shops) {
            out.add(s.withShopCode(ensure(c, UUID.fromString(s.id()))));
        }
        return out;
    }

    /** The shop's code, given now if it has none. */
    static String ensure(Connection c, UUID shopId) throws SQLException {
        return ensure(c, shopId, RNG);
    }

    /**
     * The shop's code, given now from {@code rng} if it has none; {@link IllegalStateException}
     * after {@link #MAX_TRIES} codes that other shops hold. The shop row must exist.
     */
    static String ensure(Connection c, UUID shopId, RandomGenerator rng) throws SQLException {
        for (int tries = 0; ; ) {
            String held = Sql.one(c, "SELECT code FROM shop WHERE id = ?", rs -> rs.getString(1), shopId);
            if (held != null) {
                return held;
            }
            if (tries == MAX_TRIES) {
                LOG.errorf("shop %s got no shop code: %d codes in a row were taken", shopId, MAX_TRIES);
                throw new IllegalStateException("no free shop code after " + MAX_TRIES + " tries");
            }
            tries++;
            if (set(c, shopId, random(rng))) {
                LOG.infof("shop %s got its shop code", shopId);
            }
            // Read again: this code, another request's code for the same shop, or none (taken) and try again.
        }
    }

    /** Sets the code if the shop has none; false when it had one or another shop holds this code. */
    private static boolean set(Connection c, UUID shopId, String code) throws SQLException {
        // In a transaction a failed statement aborts it, so the update gets a savepoint to go back to.
        boolean inTransaction = !c.getAutoCommit();
        if (inTransaction) {
            Sql.update(c, "SAVEPOINT shop_code");
        }
        try {
            int n = Sql.update(c, "UPDATE shop SET code = ? WHERE id = ? AND code IS NULL", code, shopId);
            if (inTransaction) {
                Sql.update(c, "RELEASE SAVEPOINT shop_code");
            }
            return n == 1;
        } catch (SQLException e) {
            if (!UNIQUE_VIOLATION.equals(e.getSQLState())) {
                throw e;
            }
            if (inTransaction) {
                Sql.update(c, "ROLLBACK TO SAVEPOINT shop_code");
                Sql.update(c, "RELEASE SAVEPOINT shop_code");
            }
            LOG.infof("shop %s: a random shop code was taken, trying another", shopId);
            return false;
        }
    }
}
