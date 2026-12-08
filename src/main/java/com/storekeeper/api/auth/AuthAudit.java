package com.storekeeper.api.auth;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

/**
 * Rows of {@code auth_audit} (V16), written on the caller's connection so they commit or roll
 * back with the change they record. Only ids, an event type and a time: never a PIN, a recovery
 * code or a token.
 */
final class AuthAudit {

    /** A signed-in owner made a new recovery code. */
    static final String OWNER_NEW_RECOVERY_CODE = "OWNER_NEW_RECOVERY_CODE";

    private AuthAudit() {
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
