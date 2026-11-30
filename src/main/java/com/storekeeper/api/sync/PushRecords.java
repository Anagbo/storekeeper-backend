package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Caller;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Parses and checks one pushed record. Wire format: contract/README.md.
 * Times are ISO-8601 instants in device time, for example {@code 2026-11-30T08:00:00Z}.
 */
public final class PushRecords {

    /** A device clock may be ahead by at most this much. */
    public static final Duration MAX_CLOCK_AHEAD = Duration.ofDays(1);

    /** Thing envelope keys that are never stored as fields (the server works them out). */
    private static final List<String> THING_ENVELOPE_KEYS = List.of("id", "shopId", "kind", "updatedAt");

    public static final String INVALID = "invalid";
    public static final String SHOP_NOT_ALLOWED = "shop_not_allowed";
    public static final String SHOP_MISMATCH = "shop_mismatch";
    public static final String UNKNOWN_TYPE = "unknown_type";
    public static final String UNKNOWN_KIND = "unknown_kind";
    public static final String FUTURE_TIME = "future_time";
    public static final String NON_INTEGER_MONEY = "non_integer_money";
    public static final String CONFLICT = "conflict";

    public record Event(UUID id, UUID shopId, UUID deviceId, UUID actorId, String type, int v,
            Instant createdAt, UUID reversalOf, ObjectNode payload) {
    }

    public record Thing(UUID id, UUID shopId, String kind, String deviceId, Instant at, ObjectNode changes) {
    }

    /** Either a parsed record or the reason it was rejected; {@code id} is the raw id for the response. */
    public record Checked<T>(String id, T record, String reason) {
        boolean ok() {
            return reason == null;
        }
    }

    static final class Rejected extends RuntimeException {
        final String reason;

        Rejected(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }
    }

    private PushRecords() {
    }

    public static Checked<Event> event(JsonNode n, UUID batchShop, Caller caller, Instant now) {
        String rawId = n.path("id").asText(null);
        try {
            UUID id = uuid(n, "id");
            UUID shopId = shop(n, batchShop, caller);
            UUID deviceId = uuid(n, "deviceId");
            UUID actorId = uuid(n, "actorId");
            String type = text(n, "type");
            if (!SyncTypes.isEventType(type)) {
                throw new Rejected(UNKNOWN_TYPE);
            }
            JsonNode v = n.get("v");
            if (v == null || !v.canConvertToInt() || !v.isIntegralNumber() || v.asInt() < 1 || v.asInt() > Short.MAX_VALUE) {
                throw new Rejected(INVALID);
            }
            Instant createdAt = notAhead(instant(n.get("createdAt")), now);
            JsonNode rev = n.get("reversalOf");
            UUID reversalOf = rev == null || rev.isNull() ? null : uuid(n, "reversalOf");
            JsonNode payload = n.get("payload");
            if (payload == null || !payload.isObject()) {
                throw new Rejected(INVALID);
            }
            checkMoney(payload);
            return new Checked<>(rawId, new Event(id, shopId, deviceId, actorId, type, v.asInt(), createdAt,
                    reversalOf, (ObjectNode) payload), null);
        } catch (Rejected r) {
            return new Checked<>(rawId, null, r.reason);
        }
    }

    public static Checked<Thing> thing(JsonNode n, UUID batchShop, Caller caller, Instant now) {
        String rawId = n.path("id").asText(null);
        try {
            UUID id = uuid(n, "id");
            UUID shopId = shop(n, batchShop, caller);
            String deviceId = uuid(n, "deviceId").toString();
            String kind = text(n, "kind");
            if (!SyncTypes.isThingKind(kind)) {
                throw new Rejected(UNKNOWN_KIND);
            }
            Instant at = notAhead(instant(n.get("at")), now);
            JsonNode changes = n.get("changes");
            if (changes == null || !changes.isObject()) {
                throw new Rejected(INVALID);
            }
            ObjectNode c = ((ObjectNode) changes).deepCopy();
            c.remove(THING_ENVELOPE_KEYS);
            for (String timeField : List.of("createdAt", ThingMerge.DELETED_AT)) {
                JsonNode t = c.get(timeField);
                if (t != null && !t.isNull()) {
                    Instant parsed = notAhead(instant(t), now);
                    if (timeField.equals(ThingMerge.DELETED_AT)) {
                        // stored in a timestamptz column (microseconds): normalise so a repeat compares equal
                        c.put(timeField, parsed.truncatedTo(ChronoUnit.MICROS).toString());
                    }
                }
            }
            checkMoney(c);
            return new Checked<>(rawId, new Thing(id, shopId, kind, deviceId, at, c), null);
        } catch (Rejected r) {
            return new Checked<>(rawId, null, r.reason);
        }
    }

    /** Every field whose name ends in "pesewas" (any case) must be an integer or null, at any depth. */
    static void checkMoney(JsonNode node) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode v = e.getValue();
                if (e.getKey().toLowerCase().endsWith("pesewas") && !(v.isNull() || v.isIntegralNumber())) {
                    throw new Rejected(NON_INTEGER_MONEY);
                }
                checkMoney(v);
            }
        } else if (node.isArray()) {
            for (JsonNode v : node) {
                checkMoney(v);
            }
        }
    }

    private static UUID shop(JsonNode n, UUID batchShop, Caller caller) {
        UUID shopId = uuid(n, "shopId");
        if (!caller.mayAccess(shopId)) {
            throw new Rejected(SHOP_NOT_ALLOWED);
        }
        if (!shopId.equals(batchShop)) {
            throw new Rejected(SHOP_MISMATCH);
        }
        return shopId;
    }

    private static Instant notAhead(Instant t, Instant now) {
        if (t.isAfter(now.plus(MAX_CLOCK_AHEAD))) {
            throw new Rejected(FUTURE_TIME);
        }
        return t;
    }

    private static Instant instant(JsonNode v) {
        if (v == null || !v.isTextual()) {
            throw new Rejected(INVALID);
        }
        try {
            return Instant.parse(v.asText());
        } catch (DateTimeParseException e) {
            throw new Rejected(INVALID);
        }
    }

    private static UUID uuid(JsonNode n, String field) {
        try {
            return UUID.fromString(text(n, field));
        } catch (IllegalArgumentException e) {
            throw new Rejected(INVALID);
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !v.isTextual()) {
            throw new Rejected(INVALID);
        }
        return v.asText();
    }
}
