package com.storekeeper.api.auth;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Rows of {@code auth_audit} (V16, counts V17, sign-in history V23), written on the caller's connection so they commit
 * or roll back with the change they record. Only ids, an event type, a time and counts: never a
 * PIN, a recovery code, a token or a record's contents.
 */
public final class AuthAudit {

    /** A signed-in owner made a new recovery code. */
    static final String OWNER_NEW_RECOVERY_CODE = "OWNER_NEW_RECOVERY_CODE";

    /** The owner of a shop pushed their phone's records back with {@code restore: true}. */
    public static final String OWNER_RESTORE_PUSH = "OWNER_RESTORE_PUSH";

    /** A right PIN at login gave a session. */
    static final String SIGN_IN_OK = "SIGN_IN_OK";

    /** A counted wrong PIN (login, change-pin, new-recovery-code). */
    static final String SIGN_IN_FAILED = "SIGN_IN_FAILED";

    /** A counted wrong recovery code. */
    static final String RECOVERY_FAILED = "RECOVERY_FAILED";

    /** The wrong try that locked the account; written next to that try's own row. */
    static final String SIGN_IN_LOCKED = "SIGN_IN_LOCKED";

    /** The person changed their own PIN. */
    static final String PIN_CHANGED = "PIN_CHANGED";

    /** An owner set a new PIN with the recovery code. */
    static final String PIN_RECOVERED = "PIN_RECOVERED";

    /** An owner gave a salesperson a new temp PIN; the row's user is the salesperson. */
    static final String STAFF_PIN_RESET = "STAFF_PIN_RESET";

    /** Support gave an owner a temp PIN. */
    static final String SUPPORT_PIN_RESET = "SUPPORT_PIN_RESET";

    /** How long the sign-in rows are kept. */
    static final Duration KEEP_SIGN_INS = Duration.ofDays(90);

    /** How long the PIN change and reset rows are kept. */
    static final Duration KEEP_PIN_CHANGES = Duration.ofDays(365);

    /** The most rows one {@link #deleteOld} deletes, so no request pays for a long backlog. */
    static final int DELETE_AT_MOST = 500;

    private AuthAudit() {
    }

    /**
     * One row of the sign-in history (V23) from a request, with the user's first shop. About one
     * call in a hundred also deletes old rows, as {@link RateLimiter} does.
     */
    static void history(Connection c, String eventType, UUID userId, UUID deviceId, Instant at) throws SQLException {
        UUID shopId = Sql.one(c, "SELECT shop_id FROM membership WHERE user_id = ? ORDER BY created_at, shop_id LIMIT 1",
                rs -> Sql.uuid(rs, "shop_id"), userId);
        record(c, eventType, shopId, userId, deviceId, at);
        if (ThreadLocalRandom.current().nextInt(100) == 0) {
            deleteOld(c, at);
        }
    }

    /**
     * Deletes history rows past their time, at most {@link #DELETE_AT_MOST}, and returns how many.
     * Rows another request is deleting are skipped, not waited for. The two older kinds
     * ({@link #OWNER_NEW_RECOVERY_CODE}, {@link #OWNER_RESTORE_PUSH}) are kept.
     */
    static int deleteOld(Connection c, Instant now) throws SQLException {
        return Sql.update(c, """
                DELETE FROM auth_audit WHERE id = ANY (ARRAY(
                  SELECT id FROM auth_audit
                  WHERE (event_type IN ('SIGN_IN_OK', 'SIGN_IN_FAILED', 'RECOVERY_FAILED', 'SIGN_IN_LOCKED') AND at < ?)
                     OR (event_type IN ('PIN_CHANGED', 'PIN_RECOVERED', 'STAFF_PIN_RESET', 'SUPPORT_PIN_RESET') AND at < ?)
                  LIMIT ? FOR UPDATE SKIP LOCKED))""",
                now.minus(KEEP_SIGN_INS), now.minus(KEEP_PIN_CHANGES), DELETE_AT_MOST);
    }

    /** One {@link #OWNER_RESTORE_PUSH} row with how many records came, were accepted and were refused. */
    public static void restorePush(Connection c, UUID shopId, UUID userId, UUID deviceId, Instant at,
            int received, int accepted, int refused) throws SQLException {
        Sql.update(c, """
                INSERT INTO auth_audit (id, shop_id, user_id, device_id, event_type, at,
                                        received_count, accepted_count, refused_count)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", UUID.randomUUID(), shopId, userId, deviceId,
                OWNER_RESTORE_PUSH, at, received, accepted, refused);
    }

    /** Writes one row; {@code shopId} and {@code deviceId} may be null. */
    static void record(Connection c, String eventType, UUID shopId, UUID userId, UUID deviceId, Instant at)
            throws SQLException {
        Sql.update(c, """
                INSERT INTO auth_audit (id, shop_id, user_id, device_id, event_type, at)
                VALUES (?, ?, ?, ?, ?, ?)""", UUID.randomUUID(), shopId, userId, deviceId, eventType, at);
    }

    /** The owner's first shop (oldest owner membership), or null if they have none. */
    static UUID firstOwnedShop(Connection c, UUID userId) throws SQLException {
        return Sql.one(c, """
                SELECT shop_id FROM membership WHERE user_id = ? AND role = 'owner'
                ORDER BY created_at, shop_id LIMIT 1""", rs -> Sql.uuid(rs, "shop_id"), userId);
    }
}
