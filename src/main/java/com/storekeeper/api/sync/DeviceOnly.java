package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Data that stays on the device and is never part of a record: the customer's Ghana Card
 * number and the drawn signature strokes. A pushed record carrying a field named like them,
 * at any depth, has it removed before storage (push counts each one in the
 * {@code sync.push.cache.stripped} metric) and is otherwise accepted.
 */
public final class DeviceOnly {

    /** Metric tag for a Ghana Card number field. */
    public static final String GHANA_CARD = "ghanaCardNumber";

    /** Metric tag for a drawn-strokes field. */
    public static final String STROKES = "signatureStrokes";

    private DeviceOnly() {
    }

    /** What a field name marks as device-only, or null. Spelling and case do not matter. */
    static String classify(String field) {
        String name = PushRecords.normalised(field);
        if (name.contains("ghanacard")) {
            return GHANA_CARD;
        }
        if (name.contains("stroke")) {
            return STROKES;
        }
        return null;
    }

    /** Removes device-only fields from {@code node} in place; returns the tag of each one removed. */
    public static List<String> strip(JsonNode node) {
        List<String> removed = new ArrayList<>();
        strip(node, removed);
        return removed;
    }

    private static void strip(JsonNode node, List<String> removed) {
        if (node instanceof ObjectNode obj) {
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String tag = classify(e.getKey());
                if (tag != null) {
                    it.remove();
                    removed.add(tag);
                } else {
                    strip(e.getValue(), removed);
                }
            }
        } else if (node.isArray()) {
            for (JsonNode v : node) {
                strip(v, removed);
            }
        }
    }
}
