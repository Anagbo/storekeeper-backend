package com.storekeeper.api.sync;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Plan;
import com.storekeeper.api.access.Plans;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.auth.AuthFailure;
import com.storekeeper.api.auth.Viewers;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Reads what {@link ThingChanges} kept: who changed which price or cost, and what was deleted. */
@ApplicationScoped
public class ShopChanges {

    /** Money is pesewas and times are epoch ms. {@code levelName}, {@code old} and {@code new} may be null. */
    public record Change(long n, String kind, String thing, String thingId, String name, String levelName,
            @JsonProperty("old") Long oldValue, @JsonProperty("new") Long newValue, String byId, String byName,
            long at, long receivedAt) {
    }

    /** {@code next} is the {@code after} of the next call, also when {@code changes} is empty. */
    public record Page(List<Change> changes, long next, boolean hasMore) {
    }

    @Inject
    AgroalDataSource dataSource;

    /**
     * The shop's changes after number {@code after}, oldest first, at most {@code limit} rows looked at.
     * A row the caller may not see is left out and counts all the same, as in a pull, so {@code next}
     * always moves on. {@code caller} is the owner or a viewer by their token; the database is asked again.
     */
    @Transactional
    public Page read(Caller caller, UUID shopId, long after, int limit) {
        try (Connection c = dataSource.getConnection()) {
            SyncAccess.require(c, caller, shopId);
            if (!Plans.forShop(c, shopId).allows(Set.of(Capability.VIEW_CHANGES))) {
                throw new AuthFailure(403, Plan.NOT_IN_PLAN);
            }
            // The switch as it is now, not as it was when the token was made.
            boolean costs = OwnerOnly.Sight.of(caller.role(),
                    caller.role() == Role.VIEWER && Viewers.seesProfit(c, caller.userId())).costs();
            List<Change> changes = new ArrayList<>();
            long next = after;
            int rows = 0;
            boolean hasMore = false;
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT n, kind, thing_kind, thing_id, thing_name, level_name, old_value, new_value, by_id, by_name,
                           at, received_at
                    FROM thing_change WHERE shop_id = ? AND n > ? ORDER BY n LIMIT ?""")) {
                ps.setObject(1, shopId);
                ps.setLong(2, after);
                ps.setInt(3, limit + 1);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (rows == limit) {
                            hasMore = true;
                            break;
                        }
                        rows++;
                        next = rs.getLong("n");
                        String kind = rs.getString("kind");
                        if (costs || !kind.equals(ThingChanges.COST)) {
                            changes.add(new Change(next, kind, rs.getString("thing_kind"), rs.getString("thing_id"),
                                    rs.getString("thing_name"), rs.getString("level_name"),
                                    rs.getObject("old_value", Long.class), rs.getObject("new_value", Long.class),
                                    rs.getString("by_id"), rs.getString("by_name"), ms(rs, "at"),
                                    ms(rs, "received_at")));
                        }
                    }
                }
            }
            return new Page(changes, next, hasMore);
        } catch (SQLException e) {
            throw new IllegalStateException("read changes failed", e);
        }
    }

    private static long ms(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant().toEpochMilli();
    }
}
