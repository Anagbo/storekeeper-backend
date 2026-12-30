package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Caller;
import com.storekeeper.api.sync.PushRecords.Thing;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * What one push changes about prices, costs and deletions, kept in {@code thing_change} (V30) for the
 * owner and the viewers to read ({@link ShopChanges}): old value, new value, who and when.
 *
 * <p>{@link #stored} is told of every thing a push stores, and notes a change only when the stored value
 * became another one. A new item is no change, nor are its prices at the levels that come in the same
 * push. A first level price of an item that was there already is one: until then the item's own price
 * counted. {@link #write} stores all of a push's changes with one statement, in the push's transaction.
 *
 * <p>An owner's restore push is noted by the same rule, so it cannot change a price in silence. Only a
 * first level price is no change there, whatever is stored: after a wipe an item and its level prices can
 * come back in different pushes, and such a restore leaves no rows.
 *
 * <p>Who is the person of the access token. A record's {@code actorId} is that person or missing
 * ({@link PushRecords}), except in a restore, where it may be anyone and is not believed: the owner who
 * sends the restore changes the value. A thing never names a seller: on a shared phone it is the account
 * signed in.
 */
final class ThingChanges {

    /** The item's own selling price in a product thing's data, as the app writes it. */
    static final String ITEM_PRICE = "defaultPricePesewas";

    /** The one kind of change that shows a cost. */
    static final String COST = "cost";

    private static final String PRODUCT = "product";
    private static final String ITEM = "item";
    private static final String CUSTOMER = "customer";

    private record Change(String kind, String thingKind, UUID thingId, String name, UUID levelId, Long before,
            Long after, long at) {
    }

    private final List<Change> changes = new ArrayList<>();
    private final Set<UUID> newItems = new HashSet<>();
    private final boolean restore;

    ThingChanges(boolean restore) {
        this.restore = restore;
    }

    /** A thing was stored; {@code before} is null for a new one. */
    void stored(Thing t, ThingMerge.State before, ThingMerge.State after) {
        switch (t.kind()) {
            case PRODUCT -> {
                if (before == null) {
                    newItems.add(t.id());
                    return;
                }
                String name = text(after.fields(), "name");
                value("price", t, name, money(before.fields().get(ITEM_PRICE)), money(after.fields().get(ITEM_PRICE)));
                value(COST, t, name, cost(before.fields()), cost(after.fields()));
                deletion(t, ITEM, name, before, after);
            }
            case CUSTOMER -> {
                if (before != null) {
                    deletion(t, CUSTOMER, text(after.fields(), "name"), before, after);
                }
            }
            case PriceLevels.ITEM_PRICE -> levelPrice(t, before, after);
            default -> { }
        }
    }

    private void value(String kind, Thing t, String name, Long before, Long after) {
        if (!Objects.equals(before, after)) {
            changes.add(new Change(kind, ITEM, t.id(), name, null, before, after, t.at()));
        }
    }

    private void deletion(Thing t, String thingKind, String name, ThingMerge.State before, ThingMerge.State after) {
        boolean deleted = after.deletedAt() != null;
        if (deleted != (before.deletedAt() != null)) {
            changes.add(new Change(deleted ? "deleted" : "restored", thingKind, t.id(), name, null, null, null, t.at()));
        }
    }

    /** A deleted item price is no price. One that counts names its item and its level, and they never change. */
    private void levelPrice(Thing t, ThingMerge.State before, ThingMerge.State after) {
        Long old = before == null ? null : levelPrice(before);
        Long now = levelPrice(after);
        if (Objects.equals(old, now)) {
            return;
        }
        UUID item = UUID.fromString(after.fields().get(PriceLevels.PRODUCT_ID).asText());
        if (before == null && (restore || newItems.contains(item))) {
            return;
        }
        UUID level = UUID.fromString(after.fields().get(PriceLevels.LEVEL_ID).asText());
        // The item's name is not on this record: write() looks it up.
        changes.add(new Change("level_price", ITEM, item, null, level, old, now, t.at()));
    }

    private static Long levelPrice(ThingMerge.State s) {
        return s.deletedAt() != null ? null : money(s.fields().get(PriceLevels.PRICE));
    }

    /** The cost under the name the app reads, else under any other spelling of it. */
    private static Long cost(ObjectNode fields) {
        Long cost = money(fields.get(SaleCostStamp.ITEM_COST));
        return cost != null ? cost : money(SyncService.storedUnderAnySpelling(fields, SaleCostStamp.ITEM_COST));
    }

    private static Long money(JsonNode v) {
        return v == null || !v.isIntegralNumber() || !v.canConvertToLong() ? null : v.asLong();
    }

    private static String text(ObjectNode fields, String field) {
        return fields.hasNonNull(field) ? fields.get(field).asText() : null;
    }

    /**
     * Stores what was noted, in that order, with one statement however many there are; none when there is
     * nothing. The caller holds the shop's lock, so the shop's numbers are committed in order.
     */
    void write(Connection c, UUID shopId, Caller caller, Instant now) throws SQLException {
        if (changes.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO thing_change (shop_id, kind, thing_kind, thing_id, thing_name, level_id, level_name,
                                          old_value, new_value, by_id, by_name, device_id, at, received_at)
                SELECT s.shop_id, r.kind, r.thing_kind, r.thing_id, COALESCE(r.name, item.data->>'name'), r.level_id,
                       level.data->>'name', r.old_value, r.new_value, s.by_id, u.name, s.device_id, r.at, s.received_at
                FROM (SELECT ?::uuid AS shop_id, ?::uuid AS by_id, ?::uuid AS device_id, ?::timestamptz AS received_at) s
                JOIN app_user u ON u.id = s.by_id
                CROSS JOIN unnest(?::text[], ?::text[], ?::uuid[], ?::text[], ?::uuid[], ?::bigint[], ?::bigint[],
                                  ?::timestamptz[]) WITH ORDINALITY
                     AS r (kind, thing_kind, thing_id, name, level_id, old_value, new_value, at, place)
                LEFT JOIN thing item ON r.kind = 'level_price' AND item.id = r.thing_id AND item.shop_id = s.shop_id
                LEFT JOIN thing level ON level.id = r.level_id AND level.shop_id = s.shop_id
                ORDER BY r.place""")) {
            ps.setObject(1, shopId);
            ps.setObject(2, caller.userId());
            ps.setObject(3, caller.deviceId());
            ps.setObject(4, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
            ps.setArray(5, c.createArrayOf("text", column(Change::kind)));
            ps.setArray(6, c.createArrayOf("text", column(Change::thingKind)));
            ps.setArray(7, c.createArrayOf("uuid", column(Change::thingId)));
            ps.setArray(8, c.createArrayOf("text", column(Change::name)));
            ps.setArray(9, c.createArrayOf("uuid", column(Change::levelId)));
            ps.setArray(10, c.createArrayOf("bigint", column(Change::before)));
            ps.setArray(11, c.createArrayOf("bigint", column(Change::after)));
            ps.setArray(12, c.createArrayOf("timestamptz",
                    column(x -> OffsetDateTime.ofInstant(Instant.ofEpochMilli(x.at()), ZoneOffset.UTC))));
            if (ps.executeUpdate() != changes.size()) {
                throw new IllegalStateException("not every change was kept"); // the whole push is undone
            }
        }
    }

    private Object[] column(Function<Change, Object> value) {
        return changes.stream().map(value).toArray();
    }
}
