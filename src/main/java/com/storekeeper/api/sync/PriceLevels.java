package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.sync.PushRecords.Event;
import com.storekeeper.api.sync.PushRecords.Thing;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A shop's price levels (contract/README.md "Price levels"). A level is a {@code priceLevel} thing
 * and an item's price at a level an {@code itemPrice} thing. Every shop has exactly one base level,
 * whose price is the item's own price and whose name is null. The server never computes a price: it
 * stores what the app sends and checks the rules below.
 *
 * <p>An instance checks the records of one push against the shop's levels. The push holds the shop's
 * lock and applies the levels in a batch before anything that names them. In a restore push the
 * records were accepted once and arrive in any order, so what they name is not looked up.
 */
public final class PriceLevels {

    public static final String LEVEL = "priceLevel";
    public static final String ITEM_PRICE = "itemPrice";

    static final String NAME = "name";
    static final String IS_BASE = "isBase";
    static final String ARCHIVED_AT = "archivedAt";
    static final String LEVEL_ID = "priceLevelId";
    /** A customer's levels besides the base level. */
    static final String ALLOWED_LEVEL_IDS = "allowedPriceLevelIds";
    static final String PRODUCT_ID = "productId";
    static final String PRICE = "pricePesewas";
    static final String PRICE_SOURCE = "priceSource";

    /** Where a line's price came from: the level's own price, the base price for want of one, or typed. */
    public static final Set<String> SOURCES = Set.of("level", "fallback", "manual");

    /** The most levels a shop may have that are not archived, the base level included. */
    public static final int MAX_ACTIVE = 5;

    /** The most level ids a customer's list may hold; above {@link #MAX_ACTIVE}, as archived ids may stay in it. */
    public static final int MAX_ALLOWED_LEVELS = 20;

    private record Level(boolean base, Long archivedAt) {
        boolean open(long at) {
            return archivedAt == null || at < archivedAt;
        }
    }

    private final Connection c;
    private final UUID shopId;
    private final boolean restore;
    private Map<UUID, Level> levels;

    PriceLevels(Connection c, UUID shopId, boolean restore) {
        this.c = c;
        this.shopId = shopId;
        this.restore = restore;
    }

    /**
     * Makes the base level of a shop just created, in the caller's transaction. Its id is made from
     * the shop's id (V25), so a shop registered again after a wipe gets the same base level.
     */
    public static void createBase(Connection c, UUID shopId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT create_base_price_level(?)")) {
            ps.setObject(1, shopId);
            ps.execute();
        }
    }

    /**
     * True when a sale names a level that is not the shop's. An archived level is accepted: the sale
     * is history of what happened, and one made offline is never lost.
     */
    boolean refuses(Event e) throws SQLException {
        if (restore || !e.type().equals("transaction")) {
            return false;
        }
        for (UUID id : PushRecords.saleLevelIds(e.payload())) {
            if (!levels().containsKey(id)) {
                return true;
            }
        }
        return false;
    }

    /** True when the change breaks a rule; {@code merged} is what would be stored, {@code current} null for a new record. */
    boolean refuses(Thing t, ThingMerge.State current, ThingMerge.State merged) throws SQLException {
        return switch (t.kind()) {
            case LEVEL -> refusesLevel(t, current, merged);
            case ITEM_PRICE -> refusesItemPrice(t, current, merged);
            case "customer" -> refusesCustomer(t, current, merged);
            default -> false;
        };
    }

    private boolean refusesLevel(Thing t, ThingMerge.State current, ThingMerge.State merged) throws SQLException {
        ObjectNode changes = t.changes();
        if (changes.hasNonNull(ThingMerge.DELETED_AT)) {
            return true; // a level is archived, never deleted: old sales show its name
        }
        if (current != null && current.fields().path(IS_BASE).asBoolean()) {
            // The base level's fixed fields may be sent again as they are, never changed.
            return changes.hasNonNull(NAME) || changes.hasNonNull(ARCHIVED_AT)
                    || changes.has(IS_BASE) && !changes.get(IS_BASE).asBoolean();
        }
        ObjectNode fields = merged.fields();
        if (changes.path(IS_BASE).asBoolean() || !fields.hasNonNull(NAME)) {
            return true; // a second base level, or a level without a name
        }
        if (fields.hasNonNull(ARCHIVED_AT)) {
            return false;
        }
        boolean becomesActive = current == null || current.fields().hasNonNull(ARCHIVED_AT);
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT count(*), count(*) FILTER (WHERE lower(btrim(data->>'name')) = lower(btrim(?)))
                FROM thing WHERE shop_id = ? AND kind = 'priceLevel' AND deleted_at IS NULL
                  AND data->>'archivedAt' IS NULL AND id <> ?""")) {
            ps.setString(1, fields.get(NAME).asText());
            ps.setObject(2, shopId);
            ps.setObject(3, t.id());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(2) > 0 || becomesActive && !restore && rs.getInt(1) >= MAX_ACTIVE;
            }
        }
    }

    private boolean refusesItemPrice(Thing t, ThingMerge.State current, ThingMerge.State merged) throws SQLException {
        ObjectNode fields = merged.fields();
        if (current != null && (changed(PRODUCT_ID, current, merged) || changed(LEVEL_ID, current, merged))) {
            return true; // the item and the level are what the record is the price of
        }
        if (merged.deletedAt() != null) {
            return false;
        }
        if (!fields.hasNonNull(PRODUCT_ID) || !fields.hasNonNull(LEVEL_ID) || !fields.hasNonNull(PRICE)) {
            return true;
        }
        if (!restore) {
            Level level = levels().get(UUID.fromString(fields.get(LEVEL_ID).asText()));
            // The base level's price is the item's own price, never a second record of it.
            if (level == null || level.base() || !level.open(t.at())) {
                return true;
            }
            if (!exists("SELECT 1 FROM thing WHERE shop_id = ? AND id = ? AND kind = 'product'",
                    UUID.fromString(fields.get(PRODUCT_ID).asText()))) {
                return true;
            }
        }
        return exists("""
                SELECT 1 FROM thing WHERE shop_id = ? AND id <> ? AND kind = 'itemPrice' AND deleted_at IS NULL
                  AND data->>'productId' = ? AND data->>'priceLevelId' = ?""", t.id(),
                fields.get(PRODUCT_ID).asText(), fields.get(LEVEL_ID).asText());
    }

    /**
     * A customer's levels are the shop's. An archived one is accepted in the list, and refused in
     * {@code priceLevelId} only when the change would make it the customer's: sending the stored one
     * again, or a change that loses the merge, never blocks the edit that comes with it.
     */
    private boolean refusesCustomer(Thing t, ThingMerge.State current, ThingMerge.State merged) throws SQLException {
        if (restore) {
            return false;
        }
        for (JsonNode allowed : t.changes().path(ALLOWED_LEVEL_IDS)) { // nothing when absent or null
            if (!levels().containsKey(UUID.fromString(allowed.asText()))) {
                return true;
            }
        }
        JsonNode id = t.changes().get(LEVEL_ID);
        if (id == null || id.isNull() || current != null && id.equals(current.fields().get(LEVEL_ID))) {
            return false;
        }
        Level level = levels().get(UUID.fromString(id.asText()));
        return level == null || !level.open(t.at()) && id.equals(merged.fields().get(LEVEL_ID));
    }

    private static boolean changed(String field, ThingMerge.State current, ThingMerge.State merged) {
        return current.fields().hasNonNull(field) && !current.fields().get(field).equals(merged.fields().get(field));
    }

    private boolean exists(String sql, Object... afterShop) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, shopId);
            for (int i = 0; i < afterShop.length; i++) {
                ps.setObject(i + 2, afterShop[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** The shop's levels, archived ones too; read once, after the batch's own levels are stored. */
    private Map<UUID, Level> levels() throws SQLException {
        if (levels == null) {
            levels = new HashMap<>();
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT id, data @> '{"isBase": true}', (data->>'archivedAt')::bigint
                    FROM thing WHERE shop_id = ? AND kind = 'priceLevel'""")) {
                ps.setObject(1, shopId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        levels.put(rs.getObject(1, UUID.class), new Level(rs.getBoolean(2), rs.getObject(3, Long.class)));
                    }
                }
            }
        }
        return levels;
    }
}
