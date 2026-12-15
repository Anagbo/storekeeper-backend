package com.storekeeper.api.auth;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * The letter of a phone in a shop, A to Z, for its receipt numbers (rules_global.receipt_identity).
 * Given by the server at the phone's first sign-in for the shop (the owner's phone of a new shop
 * is first, so it gets A), the same one on every later sign-in, and never given to another phone
 * of the shop, also after the phone is removed.
 *
 * <p>Race safe without a lock: the next free letter is inserted with {@code ON CONFLICT DO
 * NOTHING}, and the unique key on (shop, letter) means a phone that loses a race to another
 * inserts nothing; it reads again and takes the next letter.
 */
final class PhoneLetters {

    private static final Logger LOG = Logger.getLogger(PhoneLetters.class);

    /** 403 when every letter of the shop is taken. */
    static final String TOO_MANY_PHONES = "too_many_phones";

    static final int MAX_PHONES = 26;

    private PhoneLetters() {
    }

    /**
     * 403 {@code too_many_phones}. Not an {@link AuthFailure}: the sign-in's transaction rolls
     * back, so the refused phone is not kept as signed in.
     */
    static final class TooManyPhones extends WebApplicationException {
        TooManyPhones() {
            super(TOO_MANY_PHONES, Response.status(403).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", TOO_MANY_PHONES)).build());
        }
    }

    /** {@code shops} with this phone's letter in each, given now where it has none. */
    static List<AuthApi.Shop> withLetters(Connection c, List<AuthApi.Shop> shops, UUID deviceId, Instant now)
            throws SQLException {
        List<AuthApi.Shop> out = new ArrayList<>(shops.size());
        for (AuthApi.Shop s : shops) {
            out.add(s.withPhoneLetter(letter(c, UUID.fromString(s.id()), deviceId, now)));
        }
        return out;
    }

    /** The phone's letter in the shop, given now if it has none; {@link TooManyPhones} when none is free. */
    static String letter(Connection c, UUID shopId, UUID deviceId, Instant now) throws SQLException {
        // Each round either returns or sees a letter another phone took: at most one round per letter.
        for (int round = 0; round <= MAX_PHONES; round++) {
            String held = Sql.one(c, "SELECT letter FROM phone_letter WHERE shop_id = ? AND device_id = ?",
                    rs -> rs.getString(1), shopId, deviceId);
            if (held != null) {
                return held;
            }
            Set<String> used = new HashSet<>(Sql.list(c, "SELECT letter FROM phone_letter WHERE shop_id = ?",
                    rs -> rs.getString(1), shopId));
            String next = null;
            for (char l = 'A'; l <= 'Z' && next == null; l++) {
                if (!used.contains(String.valueOf(l))) {
                    next = String.valueOf(l);
                }
            }
            if (next == null) {
                LOG.infof("device %s refused in shop %s: all %d phone letters are taken", deviceId, shopId,
                        MAX_PHONES);
                throw new TooManyPhones();
            }
            if (Sql.update(c, """
                    INSERT INTO phone_letter (shop_id, device_id, letter, assigned_at) VALUES (?, ?, ?, ?)
                    ON CONFLICT DO NOTHING""", shopId, deviceId, next, now) == 1) {
                LOG.infof("device %s got phone letter %s in shop %s", deviceId, next, shopId);
                return next;
            }
        }
        throw new IllegalStateException("no phone letter after " + (MAX_PHONES + 1) + " rounds");
    }
}
