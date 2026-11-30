package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;

/**
 * Field-by-field last-write-wins merge for things (design 3.4, data model 4).
 *
 * <p>State is {@code fields} (every field, including {@code deletedAt}) and
 * {@code clock} ({@code {"field": {"t": "<ISO instant>", "d": "<deviceId>"}}}).
 * A change is {@code {field: value}} stamped with {@code (at, deviceId)}.
 * For each field the later {@code (t, d)} wins; a full tie is broken by the value's
 * JSON text so the result never depends on arrival order.
 *
 * <p>{@code deletedAt} is an ordinary field: a tombstone beats any older update, and
 * an update that does not touch {@code deletedAt} never brings a thing back. Only a
 * newer explicit {@code deletedAt: null} restores it.
 *
 * <p>Pure and deterministic: idempotent and commutative, tested in ThingMergeTest.
 */
public final class ThingMerge {

    public static final String DELETED_AT = "deletedAt";

    public record State(ObjectNode fields, ObjectNode clock) {

        public static State empty() {
            return new State(JsonNodeFactory.instance.objectNode(), JsonNodeFactory.instance.objectNode());
        }

        public State copy() {
            return new State(fields.deepCopy(), clock.deepCopy());
        }

        /** The latest t in the clock, or null if nothing was ever written. */
        public Instant updatedAt() {
            Instant max = null;
            for (JsonNode entry : clock) {
                Instant t = Instant.parse(entry.get("t").asText());
                if (max == null || t.isAfter(max)) {
                    max = t;
                }
            }
            return max;
        }

        /** The data column: every field except deletedAt. */
        public ObjectNode data() {
            ObjectNode d = fields.deepCopy();
            d.remove(DELETED_AT);
            return d;
        }

        public Instant deletedAt() {
            JsonNode v = fields.get(DELETED_AT);
            return v == null || v.isNull() ? null : Instant.parse(v.asText());
        }
    }

    private ThingMerge() {
    }

    /** Returns a new state; {@code current} is not changed. */
    public static State merge(State current, ObjectNode changes, Instant at, String deviceId) {
        State out = current.copy();
        String t = at.toString();
        Iterator<Map.Entry<String, JsonNode>> it = changes.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> change = it.next();
            String field = change.getKey();
            JsonNode value = change.getValue();
            JsonNode stamp = out.clock.get(field);
            if (stamp == null || wins(at, deviceId, value, stamp, out.fields.get(field))) {
                out.fields.set(field, value.deepCopy());
                ObjectNode s = out.clock.putObject(field);
                s.put("t", t);
                s.put("d", deviceId);
            }
        }
        return out;
    }

    private static boolean wins(Instant at, String deviceId, JsonNode value, JsonNode stamp, JsonNode current) {
        int byTime = at.compareTo(Instant.parse(stamp.get("t").asText()));
        if (byTime != 0) {
            return byTime > 0;
        }
        int byDevice = deviceId.compareTo(stamp.get("d").asText());
        if (byDevice != 0) {
            return byDevice > 0;
        }
        String currentText = current == null ? "null" : current.toString();
        return value.toString().compareTo(currentText) > 0;
    }
}
