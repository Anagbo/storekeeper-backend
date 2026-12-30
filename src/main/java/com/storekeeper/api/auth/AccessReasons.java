package com.storekeeper.api.auth;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Why a signed-in person lost access, read from the database as it is now, so the phone can say
 * so on every later call and not only the first: {@code removed_from_shop}, {@code device_revoked}
 * or {@code moved_shop}. Only for a caller already known (a valid access token, a stored refresh
 * token or a correct PIN): nothing here may be answered to someone who has not proved who they are.
 */
public final class AccessReasons {

    private AccessReasons() {
    }

    /**
     * True when the user belongs to no shop and an owner removed them (a {@code staff_removal} row, or
     * for a viewer a {@code viewer_link}, which is only ever ended by a removal).
     */
    static boolean removed(Connection c, UUID userId) throws SQLException {
        return Boolean.TRUE.equals(Sql.one(c, """
                SELECT NOT EXISTS (SELECT 1 FROM membership m WHERE m.user_id = ?)
                   AND (EXISTS (SELECT 1 FROM staff_removal r WHERE r.user_id = ?)
                        OR EXISTS (SELECT 1 FROM viewer_link l WHERE l.viewer_id = ?))""",
                rs -> rs.getBoolean(1), userId, userId, userId));
    }

    /** True when the device is blocked, for whatever reason. */
    static boolean deviceRevoked(Connection c, UUID deviceId) throws SQLException {
        return Boolean.TRUE.equals(Sql.one(c, "SELECT revoked_at IS NOT NULL FROM device WHERE id = ?",
                rs -> rs.getBoolean(1), deviceId));
    }

    /**
     * The refusal for a caller who may not sync {@code shopId} any more, or null when none of the
     * reasons applies (the caller then gets the generic 403). In this order: removed from the shop
     * (their own phones were blocked by the removal, so that is not the reason to show); the phone
     * blocked; moved to another shop of the owner of {@code shopId}.
     */
    public static AuthFailure forSync(Connection c, UUID userId, UUID deviceId, UUID shopId) throws SQLException {
        if (removed(c, userId)) {
            return AuthFailure.removedFromShop();
        }
        if (deviceRevoked(c, deviceId)) {
            return AuthFailure.deviceRevoked();
        }
        record Shop(String id, String name) {
        }
        Shop to = Sql.one(c, """
                SELECT s.id::text AS id,
                       COALESCE(NULLIF((SELECT t.data->>'name' FROM thing t
                                        WHERE t.shop_id = s.id AND t.id = s.id AND t.kind = 'shop'), ''), s.name) AS name
                FROM membership m JOIN shop s ON s.id = m.shop_id
                WHERE m.user_id = ? AND m.role = 'salesperson' AND m.shop_id <> ?
                  AND m.shop_id IN (SELECT o.shop_id FROM membership o
                                    WHERE o.role = 'owner' AND o.user_id IN (
                                      SELECT w.user_id FROM membership w WHERE w.shop_id = ? AND w.role = 'owner'))
                ORDER BY s.id LIMIT 1""",
                rs -> new Shop(rs.getString("id"), rs.getString("name")), userId, shopId, shopId);
        return to == null ? null : AuthFailure.movedShop(to.id(), to.name());
    }
}
