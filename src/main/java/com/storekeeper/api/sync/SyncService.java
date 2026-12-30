package com.storekeeper.api.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.Busy;
import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Plan;
import com.storekeeper.api.access.Plans;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.auth.AuthAudit;
import com.storekeeper.api.auth.AuthClock;
import com.storekeeper.api.auth.AuthFailure;
import com.storekeeper.api.auth.SharedPhones;
import com.storekeeper.api.auth.Viewers;
import com.storekeeper.api.sync.PushRecords.Checked;
import com.storekeeper.api.sync.PushRecords.Event;
import com.storekeeper.api.sync.PushRecords.Thing;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.jboss.logging.Logger;

/**
 * Applies a push batch for one shop in one transaction, holding a lock on the shop's row so
 * that, per shop, seq order equals commit order (design 3.3); a second push of the same shop at
 * the same time is answered 503 {@code busy}. Every seq comes from the global {@code sync_seq}.
 */
@ApplicationScoped
public class SyncService {

    private static final Logger LOG = Logger.getLogger(SyncService.class);

    /** Whole push refused with 404: the shop was never registered. */
    public static final String SHOP_NOT_REGISTERED = "shop_not_registered";

    /** Reason given to every record while the dev reject switch is on. */
    public static final String DEV_FORCED_REJECTION = "dev_forced_rejection";

    public record Rejection(String id, String reason) {
    }

    public record PushResult(List<String> acceptedIds, List<Rejection> rejected, long cursor) {
    }

    /** {@code soldBy} is null unless the record named a seller (shared phone). */
    public record PulledEvent(String id, String shopId, String deviceId, String actorId, String soldBy, String type,
            int v, long createdAt, long receivedAt, String reversalOf, JsonNode payload, long seq) {
    }

    /** Times are epoch ms; {@code deletedAt} is null unless the thing is a tombstone. */
    public record PulledThing(String id, String shopId, String kind, JsonNode data, JsonNode fieldClock,
            long updatedAt, Long deletedAt, long seq) {
    }

    /** {@code latestSeq} is the highest seq stored for the shop (0 when none), whatever the page holds. */
    public record PullResult(List<PulledEvent> events, List<PulledThing> things, long cursor, boolean hasMore,
            long latestSeq, UUID serverEpoch) {
    }

    /**
     * Records of one shop with {@code seq > since}, in seq order, tombstones included.
     * One statement, so events and things come from one snapshot and the cursor
     * never passes a record that was not returned. {@code latestSeq} is read after it,
     * so it is never below a seq on the page.
     */
    @Transactional
    public PullResult pull(Caller caller, UUID shopId, long since, int limit) {
        Role role = caller.role();
        List<PulledEvent> events = new ArrayList<>();
        List<PulledThing> things = new ArrayList<>();
        long cursor = since;
        int rows = 0;
        boolean hasMore = false;
        long latestSeq;
        UUID serverEpoch;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                SELECT * FROM (
                  (SELECT 'e' AS rec, seq, id, shop_id, device_id, actor_id, sold_by, type AS name, v,
                          payload AS body, NULL::jsonb AS field_clock, created_at, received_at, reversal_of,
                          NULL::timestamptz AS updated_at, NULL::timestamptz AS deleted_at
                   FROM event WHERE shop_id = ? AND seq > ? ORDER BY seq LIMIT ?)
                  UNION ALL
                  (SELECT 't', seq, id, shop_id, NULL, NULL, NULL, kind, NULL,
                          data, field_clock, NULL, NULL, NULL, updated_at, deleted_at
                   FROM thing WHERE shop_id = ? AND seq > ? ORDER BY seq LIMIT ?)
                ) r ORDER BY seq LIMIT ?""")) {
            SyncAccess.require(c, caller, shopId);
            // The switch as it is now, not as it was when the token was made.
            OwnerOnly.Sight sight = OwnerOnly.Sight.of(role,
                    role == Role.VIEWER && Viewers.seesProfit(c, caller.userId()));
            ps.setObject(1, shopId);
            ps.setLong(2, since);
            ps.setInt(3, limit + 1);
            ps.setObject(4, shopId);
            ps.setLong(5, since);
            ps.setInt(6, limit + 1);
            ps.setInt(7, limit + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rows == limit) {
                        hasMore = true;
                        break;
                    }
                    rows++;
                    long seq = rs.getLong("seq");
                    cursor = seq;
                    String name = rs.getString("name");
                    if (rs.getString("rec").equals("e")) {
                        ObjectNode payload = (ObjectNode) mapper.readTree(rs.getString("body"));
                        if (OwnerOnly.seesEvent(sight, name, payload)) {
                            OwnerOnly.hideInEvent(sight, name, payload);
                            events.add(new PulledEvent(rs.getString("id"), rs.getString("shop_id"),
                                    rs.getString("device_id"), rs.getString("actor_id"), rs.getString("sold_by"),
                                    name, rs.getInt("v"),
                                    ms(rs, "created_at"), ms(rs, "received_at"), rs.getString("reversal_of"),
                                    payload, seq));
                        }
                    } else if (OwnerOnly.seesThing(sight, name)) {
                        ObjectNode data = (ObjectNode) mapper.readTree(rs.getString("body"));
                        ObjectNode clock = (ObjectNode) mapper.readTree(rs.getString("field_clock"));
                        OwnerOnly.hideInThing(sight, name, data, clock);
                        things.add(new PulledThing(rs.getString("id"), rs.getString("shop_id"), name, data, clock,
                                ms(rs, "updated_at"), ms(rs, "deleted_at"), seq));
                    }
                }
            }
            latestSeq = cursor(c, shopId);
            try (PreparedStatement settings = c.prepareStatement("SELECT server_epoch FROM server_settings");
                    ResultSet rs = settings.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("missing server epoch");
                }
                serverEpoch = rs.getObject(1, UUID.class);
            }
            SyncAccess.seen(c, caller, clock.now());
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("pull failed", e);
        }
        return new PullResult(events, things, cursor, hasMore, latestSeq, serverEpoch);
    }

    /** A timestamptz column as epoch ms (the wire format), or null. */
    private static Long ms(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant().toEpochMilli();
    }

    @Inject
    AgroalDataSource dataSource;

    @Inject
    ObjectMapper mapper;

    @Inject
    MeterRegistry metrics;

    @Inject
    AuthClock clock;

    /** Dev only: reject every pushed record and store nothing. Off unless the owner turns it on by hand. */
    @ConfigProperty(name = "storekeeper.dev.reject-pushed-records", defaultValue = "false")
    boolean rejectPushedRecords;

    void onStart(@Observes StartupEvent ev) {
        if (rejectPushedRecords) {
            LOG.warn("DEV: rejecting all pushed records");
        }
    }

    /** The 403 for a caller whose token does not list {@code shopId} (see {@link SyncAccess#refusal}). */
    @Transactional
    public RuntimeException refusal(Caller caller, UUID shopId) {
        try (Connection c = dataSource.getConnection()) {
            return SyncAccess.refusal(c, caller, shopId);
        } catch (SQLException e) {
            throw new IllegalStateException("access check failed", e);
        }
    }

    /**
     * With {@code restore} (the owner's restore push after a server wipe) the caller must be the
     * shop's owner, else 403 {@code owner_only} and nothing is stored. The records were checked
     * with any well-formed {@code actorId} ({@link PushRecords}); here the {@code soldBy} seller
     * list and the plan are not checked, because the records were made legitimately before the
     * wipe. Everything else, the id-conflict rule included, is as for a normal push, and one
     * {@code auth_audit} row with the counts is written in the same transaction.
     */
    @Transactional
    public PushResult push(Caller caller, UUID shopId, List<Checked<Event>> events, List<Checked<Thing>> things,
            boolean restore) {
        List<String> accepted = new ArrayList<>();
        List<Rejection> rejected = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            lockShop(c, shopId);
            SyncAccess.require(c, caller, shopId);
            if (restore && !caller.isOwner()) {
                throw new AuthFailure(403, RolePermissions.OWNER_ONLY);
            }
            // The role was checked with each record (owner_only); the plan of the shop's owner comes after.
            Plan plan = Plans.forShop(c, shopId);
            Sellers sellers = new Sellers(c, caller, shopId);
            // A salesperson's sale lines get the item costs held now (SaleCostStamp); an owner's never.
            boolean stamp = caller.role() == Role.SALESPERSON && !rejectPushedRecords;
            Map<String, Long> costs = stamp ? costsAtReceipt(c, shopId, events) : Map.of();
            // A sale, a customer and an item price name price levels, and an item price its item, so what
            // is named is stored first, whatever its place in the batch. The answer keeps the batch's order.
            PriceLevels levels = new PriceLevels(c, shopId, restore);
            String[] thingReasons = new String[things.size()];
            ThingChanges changes = new ThingChanges();
            applyThings(c, caller, plan, restore, levels, changes, things, PriceLevels.LEVEL::equals, thingReasons);
            for (Checked<Event> e : events) {
                String reason = !e.ok() ? e.reason() : rejectPushedRecords ? DEV_FORCED_REJECTION
                        : !restore && sellers.refuses(e.record()) && !identical(c, e.record(), stamp)
                                ? PushRecords.INVALID_SOLD_BY
                        : !restore && outsidePlan(c, plan, e.record(), stamp) ? Plan.NOT_IN_PLAN
                        : levels.refuses(e.record()) && !identical(c, e.record(), stamp) ? PushRecords.INVALID
                        : applyEvent(c, e.record(), stamp, costs);
                record(e.id(), reason, accepted, rejected);
            }
            applyThings(c, caller, plan, restore, levels, changes, things,
                    kind -> !kind.equals(PriceLevels.LEVEL) && !kind.equals(PriceLevels.ITEM_PRICE), thingReasons);
            applyThings(c, caller, plan, restore, levels, changes, things, PriceLevels.ITEM_PRICE::equals,
                    thingReasons);
            for (int i = 0; i < thingReasons.length; i++) {
                record(things.get(i).id(), thingReasons[i], accepted, rejected);
            }
            Instant now = clock.now();
            if (!restore) { // what a restore brings back was changed before the wipe, by people it does not name
                changes.write(c, shopId, caller, now);
            }
            PushResult result = new PushResult(accepted, rejected, cursor(c, shopId));
            if (restore) {
                AuthAudit.restorePush(c, shopId, caller.userId(), caller.deviceId(), now,
                        events.size() + things.size(), accepted.size(), rejected.size());
                LOG.infof("owner %s restore push for shop %s from device %s: %d received, %d accepted, %d refused",
                        caller.userId(), shopId, caller.deviceId(), events.size() + things.size(), accepted.size(),
                        rejected.size());
            }
            SyncAccess.seen(c, caller, now);
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("push failed", e);
        }
    }

    /** Applies the things of the wanted kinds, in batch order, and puts each one's reason at its place. */
    private void applyThings(Connection c, Caller caller, Plan plan, boolean restore, PriceLevels levels,
            ThingChanges changes, List<Checked<Thing>> things, Predicate<String> wanted, String[] reasons)
            throws SQLException {
        for (int i = 0; i < reasons.length; i++) {
            Checked<Thing> t = things.get(i);
            if (!t.ok()) {
                reasons[i] = t.reason();
            } else if (wanted.test(t.record().kind())) {
                reasons[i] = rejectPushedRecords ? DEV_FORCED_REJECTION
                        : applyThing(c, caller, plan, restore, levels, changes, t.record());
            }
        }
    }

    /**
     * True when the plan does not allow what the event needs. One exception: a plan without
     * {@code set_costs} still accepts an event that is stored already, identical, so a retried push
     * of an earlier stock arrival is not refused.
     */
    private boolean outsidePlan(Connection c, Plan plan, Event e, boolean stamp) throws SQLException {
        Set<Capability> needed = RolePermissions.neededForEvent(e.type(), e.reversalOf(), e.payload());
        if (plan.allows(needed)) {
            return false;
        }
        return !onlyCostsMissing(plan, needed) || !identical(c, e, stamp);
    }

    /**
     * True when the plan does not allow what the thing change needs. A plan without
     * {@code set_costs} accepts a change whose cost fields hold what the server holds already (a
     * price edit that re-sends the unchanged cost); a new or different cost, or a cleared one, is refused.
     */
    private boolean outsidePlan(Connection c, Plan plan, Thing t) throws SQLException {
        Set<Capability> needed = RolePermissions.neededForThing(t.kind(), t.changes());
        if (plan.allows(needed)) {
            return false;
        }
        return !onlyCostsMissing(plan, needed) || costChanged(c, t);
    }

    private static boolean onlyCostsMissing(Plan plan, Set<Capability> needed) {
        return needed.stream().filter(n -> !plan.allows(Set.of(n))).allMatch(n -> n == Capability.SET_COSTS);
    }

    /** True when a cost field in the change differs from what the server holds (absent counts as null). */
    private boolean costChanged(Connection c, Thing t) throws SQLException {
        ObjectNode stored = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT data::text FROM thing WHERE id = ? AND shop_id = ?")) {
            ps.setObject(1, t.id());
            ps.setObject(2, t.shopId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    stored = (ObjectNode) mapper.readTree(rs.getString(1));
                }
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("thing is not readable", e);
        }
        for (String field : OwnerOnly.thingFields(t.kind())) {
            if (t.changes().has(field) && !sameValue(t.changes().get(field), storedUnderAnySpelling(stored, field))) {
                return true;
            }
        }
        return false;
    }

    /** The stored value of a field, whatever its spelling there ({@code cost_price_pesewas} or {@code costPricePesewas}). */
    static JsonNode storedUnderAnySpelling(ObjectNode stored, String field) {
        if (stored == null) {
            return null;
        }
        String wanted = normalisedName(field);
        JsonNode found = null;
        for (var it = stored.fields(); it.hasNext();) {
            var entry = it.next();
            if (normalisedName(entry.getKey()).equals(wanted)) {
                found = entry.getValue();
                if (!found.isNull()) {
                    break;
                }
            }
        }
        return found;
    }

    /** A field name without case, underscores or dashes, so snake_case and camelCase spellings are equal. */
    private static String normalisedName(String name) {
        return OwnerOnly.normalised(name);
    }

    /** Equal values; null and missing are the same, and numbers compare by value (900 and 900.0 are equal). */
    private static boolean sameValue(JsonNode a, JsonNode b) {
        boolean aNull = a == null || a.isNull();
        boolean bNull = b == null || b.isNull();
        if (aNull || bNull) {
            return aNull && bNull;
        }
        return a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) == 0 : a.equals(b);
    }

    /**
     * Who may be named as {@code soldBy} on the pushing phone (the device in the token) in this
     * shop. Absent is always fine, and so is the actor. Anyone else must be or ever have been on
     * this phone's seller list in this shop, also after shared was switched off or they were
     * removed (a sale a person really made is never lost); only a stranger is refused. Read from
     * the database only when a record names someone other than the actor.
     */
    private static final class Sellers {
        private final Connection c;
        private final Caller caller;
        private final UUID shopId;
        private Set<UUID> ids;

        Sellers(Connection c, Caller caller, UUID shopId) {
            this.c = c;
            this.caller = caller;
            this.shopId = shopId;
        }

        boolean refuses(Event e) throws SQLException {
            if (e.soldBy() == null || e.soldBy().equals(e.actorId())) {
                return false;
            }
            if (ids == null) {
                ids = SharedPhones.everSellerIds(c, caller.deviceId(), shopId);
            }
            return !ids.contains(e.soldBy());
        }
    }

    private void record(String id, String reason, List<String> accepted, List<Rejection> rejected) {
        if (reason == null) {
            accepted.add(id);
        } else {
            rejected.add(new Rejection(id, reason));
            metrics.counter("sync.push.rejected", "reason", reason).increment();
        }
    }

    /** PostgreSQL's {@code lock_not_available}, the answer to {@code NOWAIT} on a locked row. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    /**
     * Locks the shop's own row for this push, so that per shop seq order equals commit order (design
     * 3.3); no shared key that another shop could collide with. {@code NOWAIT}: while another push of
     * the same shop holds it, this one is answered 503 {@code busy} at once ({@link Busy}) instead of
     * holding a database connection while it waits. {@code FOR NO KEY UPDATE}: inserts elsewhere that
     * only reference the shop are not held up. Shops are made on the device and registered through
     * /v1/auth or /v1/shops; a push never creates one, so a shop with no row is 404.
     */
    private void lockShop(Connection c, UUID shopId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shop WHERE id = ? FOR NO KEY UPDATE NOWAIT")) {
            ps.setObject(1, shopId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    LOG.warnf("rejected push for unregistered shop %s", shopId);
                    throw new WebApplicationException(Response.status(404).type(MediaType.APPLICATION_JSON)
                            .entity(Map.of("error", SHOP_NOT_REGISTERED)).build());
                }
            }
        } catch (SQLException e) {
            if (!LOCK_NOT_AVAILABLE.equals(e.getSQLState())) {
                throw e;
            }
            LOG.infof("push for shop %s answered busy: another push of the shop is running", shopId);
            metrics.counter("sync.push.busy").increment();
            throw new Busy();
        }
    }

    /**
     * Returns null when accepted (new or identical), else the rejection reason. A new event is
     * stored with its sale lines stamped from {@code costs}; an event stored already is never changed.
     */
    private String applyEvent(Connection c, Event e, boolean stamp, Map<String, Long> costs) throws SQLException {
        countStripped(e.type(), DeviceOnly.strip(e.payload()));
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO event (id, shop_id, device_id, actor_id, type, v, payload, created_at, reversal_of, sold_by,
                                   seq)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::uuid, ?, nextval('sync_seq'))
                ON CONFLICT (id) DO NOTHING""")) {
            bindEvent(ps, stamp ? withCosts(e, costs) : e, 1);
            if (ps.executeUpdate() == 1) {
                return null;
            }
        }
        if (identical(c, e, stamp)) {
            return null;
        }
        LOG.warnf("rejected event %s for shop %s from device %s: id exists with different content",
                e.id(), e.shopId(), e.deviceId());
        return PushRecords.CONFLICT;
    }

    /**
     * The current cost of every item a salesperson's sale lines in this push need, by the
     * {@code productId} the lines use: one query for the whole push, read under the shop's lock.
     * Only the shop's own items that are not deleted and hold a cost are in it.
     */
    private Map<String, Long> costsAtReceipt(Connection c, UUID shopId, List<Checked<Event>> events)
            throws SQLException {
        Map<UUID, Set<String>> wanted = new HashMap<>();
        for (Checked<Event> checked : events) {
            Event e = checked.record();
            if (!checked.ok() || !SaleCostStamp.applies(e.type(), e.reversalOf(), e.payload())) {
                continue;
            }
            for (String productId : SaleCostStamp.productIdsToFill(e.payload().get(PushRecords.ITEMS_JSON).asText())) {
                try {
                    wanted.computeIfAbsent(UUID.fromString(productId), k -> new HashSet<>()).add(productId);
                } catch (IllegalArgumentException notAnId) {
                    // No item can have this id: the line keeps its empty snapshot.
                }
            }
        }
        if (wanted.isEmpty()) {
            return Map.of();
        }
        metrics.counter("sync.push.cost.lookups").increment();
        Map<String, Long> costs = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT id, data::text FROM thing
                WHERE shop_id = ? AND kind = 'product' AND deleted_at IS NULL AND id = ANY(?)""")) {
            ps.setObject(1, shopId);
            ps.setArray(2, c.createArrayOf("uuid", wanted.keySet().toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode data = (ObjectNode) mapper.readTree(rs.getString(2));
                    Long cost = SaleCostStamp.cost(storedUnderAnySpelling(data, SaleCostStamp.ITEM_COST));
                    if (cost != null) {
                        wanted.get(rs.getObject(1, UUID.class)).forEach(productId -> costs.put(productId, cost));
                    }
                }
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("thing is not readable", e);
        }
        return costs;
    }

    /** The event with its sale lines stamped from {@code costs}; the same event when nothing is filled. */
    private static Event withCosts(Event e, Map<String, Long> costs) {
        if (costs.isEmpty() || !SaleCostStamp.applies(e.type(), e.reversalOf(), e.payload())) {
            return e;
        }
        String lines = e.payload().get(PushRecords.ITEMS_JSON).asText();
        String stamped = SaleCostStamp.stamp(lines, costs);
        if (stamped.equals(lines)) {
            return e;
        }
        ObjectNode payload = e.payload().deepCopy();
        payload.put(PushRecords.ITEMS_JSON, stamped);
        return new Event(e.id(), e.shopId(), e.deviceId(), e.actorId(), e.soldBy(), e.type(), e.v(), e.createdAt(),
                e.reversalOf(), payload);
    }

    /**
     * True when this event is stored already. A repeat of an accepted push is accepted again,
     * even if the seller it names has since left the phone's list. With {@code stamp} (a
     * salesperson's push) the stored sale may hold the snapshots it was stamped with when it was
     * first received: the pushed lines are stamped with those same snapshots and then compared,
     * so a retry matches whatever the item costs are now.
     */
    private boolean identical(Connection c, Event e, boolean stamp) throws SQLException {
        if (identical(c, e)) {
            return true;
        }
        if (!stamp || !SaleCostStamp.applies(e.type(), e.reversalOf(), e.payload())) {
            return false;
        }
        String storedLines = null;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT payload->>'items_json' FROM event WHERE id = ? AND shop_id = ?")) {
            ps.setObject(1, e.id());
            ps.setObject(2, e.shopId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    storedLines = rs.getString(1);
                }
            }
        }
        if (storedLines == null) {
            return false;
        }
        Event stamped = withCosts(e, SaleCostStamp.snapshots(storedLines));
        return stamped != e && identical(c, stamped);
    }

    /** True when this exact event is stored already. */
    private boolean identical(Connection c, Event e) throws SQLException {
        DeviceOnly.strip(e.payload()); // as stored; stripping twice changes nothing
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT shop_id = ? AND device_id = ? AND actor_id = ? AND type = ? AND v = ?
                       AND payload = ?::jsonb AND created_at = ? AND reversal_of IS NOT DISTINCT FROM ?::uuid
                       AND sold_by IS NOT DISTINCT FROM ?
                FROM event WHERE id = ?""")) {
            bindEvent(ps, e, 0);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /** Binds the event columns; with {@code idFirst = 1} the id leads, with 0 it trails. */
    private void bindEvent(PreparedStatement ps, Event e, int idFirst) throws SQLException {
        int i = 1;
        if (idFirst == 1) {
            ps.setObject(i++, e.id());
        }
        ps.setObject(i++, e.shopId());
        ps.setObject(i++, e.deviceId());
        ps.setObject(i++, e.actorId());
        ps.setString(i++, e.type());
        ps.setShort(i++, (short) e.v());
        ps.setString(i++, json(e.payload()));
        ps.setObject(i++, time(e.createdAt()));
        if (e.reversalOf() == null) {
            ps.setNull(i++, Types.VARCHAR);
        } else {
            ps.setString(i++, e.reversalOf().toString());
        }
        if (e.soldBy() == null) {
            ps.setNull(i++, Types.OTHER);
        } else {
            ps.setObject(i++, e.soldBy());
        }
        if (idFirst == 0) {
            ps.setObject(i, e.id());
        }
    }

    /** Returns null when accepted, else the rejection reason. What it stores is told to {@code kept}. */
    private String applyThing(Connection c, Caller caller, Plan plan, boolean restore, PriceLevels levels,
            ThingChanges kept, Thing t) throws SQLException {
        ThingMerge.State current = null;
        boolean conflict = false;
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT shop_id, kind, data::text, field_clock::text, deleted_at
                FROM thing WHERE id = ? FOR UPDATE""")) {
            ps.setObject(1, t.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    conflict = !t.shopId().equals(rs.getObject(1)) || !t.kind().equals(rs.getString(2));
                    if (!conflict) {
                        current = load(rs.getString(3), rs.getString(4), rs.getObject(5, OffsetDateTime.class));
                    }
                }
            }
        }
        if (!RolePermissions.mayChangeStoredThing(caller.role(), t.kind(), t.changes(), current)) {
            return RolePermissions.OWNER_ONLY;
        }
        if (!restore && outsidePlan(c, plan, t)) {
            return Plan.NOT_IN_PLAN;
        }
        if (conflict) {
            // The same words as for an event: the log never says where else the id is used.
            LOG.warnf("rejected thing %s for shop %s: id exists with different content", t.id(), t.shopId());
            return PushRecords.CONFLICT;
        }
        ObjectNode changes = stripCache(t);
        if (current == null && changes.isEmpty()) {
            return null;
        }
        ThingMerge.State base = current == null ? ThingMerge.State.empty() : current;
        ThingMerge.State merged = ThingMerge.merge(base, changes, t.at(), t.deviceId());
        if (levels.refuses(t, current, merged)) {
            return PushRecords.INVALID;
        }
        if (current == null) {
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO thing (id, shop_id, kind, data, field_clock, updated_at, deleted_at, seq)
                    VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, nextval('sync_seq'))""")) {
                ps.setObject(1, t.id());
                ps.setObject(2, t.shopId());
                ps.setString(3, t.kind());
                ps.setString(4, json(merged.data()));
                ps.setString(5, json(merged.clock()));
                ps.setObject(6, time(merged.updatedAt()));
                ps.setObject(7, time(merged.deletedAt()));
                ps.executeUpdate();
            }
        } else if (!merged.fields().equals(current.fields()) || !merged.clock().equals(current.clock())) {
            try (PreparedStatement ps = c.prepareStatement("""
                    UPDATE thing SET data = ?::jsonb, field_clock = ?::jsonb, updated_at = ?, deleted_at = ?,
                                     seq = nextval('sync_seq')
                    WHERE shop_id = ? AND id = ?""")) {
                ps.setString(1, json(merged.data()));
                ps.setString(2, json(merged.clock()));
                ps.setObject(3, time(merged.updatedAt()));
                ps.setObject(4, time(merged.deletedAt()));
                ps.setObject(5, t.shopId());
                ps.setObject(6, t.id());
                ps.executeUpdate();
            }
        } else {
            return null; // nothing stored
        }
        kept.stored(t, current, merged);
        return null;
    }

    private ObjectNode stripCache(Thing t) {
        ObjectNode changes = t.changes();
        for (String field : CacheFields.forKind(t.kind())) {
            if (changes.remove(field) != null) {
                metrics.counter("sync.push.cache.stripped", "kind", t.kind(), "field", field).increment();
            }
        }
        countStripped(t.kind(), DeviceOnly.strip(changes));
        return changes;
    }

    /** Counts device-only fields removed from a record of {@code kind} (thing kind or event type). */
    private void countStripped(String kind, List<String> tags) {
        for (String tag : tags) {
            metrics.counter("sync.push.cache.stripped", "kind", kind, "field", tag).increment();
        }
    }

    private ThingMerge.State load(String data, String clock, OffsetDateTime deletedAt) {
        try {
            ObjectNode fields = (ObjectNode) mapper.readTree(data);
            ObjectNode fieldClock = (ObjectNode) mapper.readTree(clock);
            if (deletedAt != null) {
                fields.put(ThingMerge.DELETED_AT, deletedAt.toInstant().toEpochMilli());
            } else if (fieldClock.has(ThingMerge.DELETED_AT)) {
                fields.putNull(ThingMerge.DELETED_AT);
            }
            return new ThingMerge.State(fields, fieldClock);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static long cursor(Connection c, UUID shopId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT GREATEST(COALESCE((SELECT max(seq) FROM event WHERE shop_id = ?), 0),
                                COALESCE((SELECT max(seq) FROM thing WHERE shop_id = ?), 0))""")) {
            ps.setObject(1, shopId);
            ps.setObject(2, shopId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private String json(Object node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Epoch ms (the wire format) for a timestamptz column; ms fit it exactly, so values round-trip. */
    private static OffsetDateTime time(Long epochMs) {
        return epochMs == null ? null : OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
    }
}
