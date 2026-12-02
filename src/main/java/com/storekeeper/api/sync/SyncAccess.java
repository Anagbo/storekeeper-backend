package com.storekeeper.api.sync;

import com.storekeeper.api.access.Caller;
import jakarta.ws.rs.ForbiddenException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Checks a sync call against the database as it is now. An access token lives 15 minutes, so on
 * its own it would let a removed or moved salesperson, or a blocked device, go on until it expires.
 */
final class SyncAccess {

    /** A device's last seen time is written at most once in this long. */
    static final Duration SEEN_EVERY = Duration.ofMinutes(5);

    private SyncAccess() {
    }

    /** Notes that the caller's device (from the token) synced, unless it was noted in the last {@link #SEEN_EVERY}. */
    static void seen(Connection c, Caller caller, Instant now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                UPDATE device SET last_seen_at = ?
                WHERE id = ? AND (last_seen_at IS NULL OR last_seen_at <= ?)""")) {
            ps.setObject(1, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
            ps.setObject(2, caller.deviceId());
            ps.setObject(3, OffsetDateTime.ofInstant(now.minus(SEEN_EVERY), ZoneOffset.UTC));
            ps.executeUpdate();
        }
    }

    /**
     * 403 unless the caller still has this role in the shop and their device is not blocked.
     * A shop that was never registered has no members; that case is left to the caller.
     */
    static void require(Connection c, Caller caller, UUID shopId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT (EXISTS (SELECT 1 FROM membership WHERE user_id = ? AND shop_id = ? AND role = ?)
                        OR NOT EXISTS (SELECT 1 FROM shop WHERE id = ?))
                   AND NOT EXISTS (SELECT 1 FROM device WHERE id = ? AND revoked_at IS NOT NULL)""")) {
            ps.setObject(1, caller.userId());
            ps.setObject(2, shopId);
            ps.setString(3, caller.role().claim());
            ps.setObject(4, shopId);
            ps.setObject(5, caller.deviceId());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (!rs.getBoolean(1)) {
                    throw new ForbiddenException("access ended");
                }
            }
        }
    }
}
