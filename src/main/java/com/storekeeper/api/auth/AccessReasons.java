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
     * 403 {@code removed_from_shop} when the user belongs to no shop and an owner removed them, else
     * null. A salesperson has a {@code staff_removal} row then and hears only that; a viewer has an ended
     * {@code viewer_link} and also hears who removed them and when.
     */
    static AuthFailure removal(Connection c, UUID userId) throws SQLException {
        if (Sql.one(c, "SELECT 1 FROM membership m WHERE m.user_id = ? LIMIT 1", rs -> 1, userId) != null) {
            return null;
        }
        if (Sql.one(c, "SELECT 1 FROM staff_removal r WHERE r.user_id = ?", rs -> 1, userId) != null) {
            return AuthFailure.removedFromShop();
        }
        return Sql.one(c, """
                SELECT o.name, l.removed_at FROM viewer_link l JOIN app_user o ON o.id = l.removed_by
                WHERE l.viewer_id = ? ORDER BY l.removed_at DESC LIMIT 1""",
                rs -> AuthFailure.removedFromShop(rs.getString("name"), Sql.instant(rs, "removed_at").toEpochMilli()),
                userId);
    }

    /**
     * 403 {@code device_revoked} for a user who proved who they are, on a phone that is blocked. A viewer
     * also hears who blocked it and when, if it was the owner whose viewer they are: another owner's name
     * is not theirs to know, and a block from before V29 has no name.
     */
    static AuthFailure phoneBlocked(Connection c, UUID userId, UUID deviceId) throws SQLException {
        AuthFailure named = Sql.one(c, """
                SELECT o.name, d.revoked_at FROM device d
                JOIN viewer_link l ON l.owner_id = d.revoked_by AND l.viewer_id = ? AND l.removed_at IS NULL
                JOIN app_user o ON o.id = l.owner_id
                WHERE d.id = ? AND d.revoked_at IS NOT NULL""",
                rs -> AuthFailure.deviceRevoked(rs.getString("name"), Sql.instant(rs, "revoked_at").toEpochMilli()),
                userId, deviceId);
        return named != null ? named : AuthFailure.deviceRevoked();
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
        AuthFailure removal = removal(c, userId);
        if (removal != null) {
            return removal;
        }
        if (deviceRevoked(c, deviceId)) {
            return phoneBlocked(c, userId, deviceId);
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
