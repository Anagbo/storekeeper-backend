package com.storekeeper.api.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The cost snapshot of a salesperson's sale lines (rules_global.salesperson_cost_stamp). A
 * salesperson's phone holds no costs, so its lines carry {@code cost_at_sale_pesewas: null}; when
 * the server first receives the sale it fills each empty snapshot with the item's cost it holds
 * then, once. Pure: the costs are looked up by the caller.
 *
 * <p>A snapshot is empty when no spelling of it holds a value. A value already there is never
 * replaced; a line without a {@code productId} (the Other amount line) and a line whose item has
 * no cost are left as they are. Every other key of a line stays, in its order; the filled key
 * keeps its place, or is added last when the line had none. Zero is a cost.
 */
public final class SaleCostStamp {

    /** The snapshot key, as the app writes it. */
    public static final String SNAPSHOT = "cost_at_sale_pesewas";

    /** The item's cost in a product thing's data (any spelling of it is read as the same cost). */
    public static final String ITEM_COST = "cost_price_pesewas";

    private static final Set<String> SNAPSHOT_SPELLINGS = OwnerOnly.LINE_FIELDS.get("transaction");

    private static final String PRODUCT_ID = "productId";

    /** Floats stay exact decimals, so a line's other numbers are written back as they were sent. */
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    private SaleCostStamp() {
    }

    /** True for a sale-type transaction that is no reversal: the records whose lines are stamped. */
    public static boolean applies(String type, UUID reversalOf, JsonNode payload) {
        return type.equals("transaction") && reversalOf == null
                && PushRecords.SALE_TRANSACTIONS.contains(payload.path("type").asText())
                && payload.path(PushRecords.ITEMS_JSON).isTextual();
    }

    /** The lines with each empty snapshot filled from {@code costs} (productId to cost); a new list. */
    public static ArrayNode fill(ArrayNode lines, Map<String, Long> costs) {
        ArrayNode out = lines.deepCopy();
        for (JsonNode line : out) {
            String productId = productIdToFill(line);
            Long cost = productId == null ? null : costs.get(productId);
            if (cost != null) {
                ((ObjectNode) line).put(SNAPSHOT, cost.longValue());
            }
        }
        return out;
    }

    /** The product ids of the lines with an empty snapshot, in line order, each once. */
    public static Set<String> productIdsToFill(String itemsJson) {
        Set<String> ids = new LinkedHashSet<>();
        ArrayNode lines = lines(itemsJson);
        if (lines != null) {
            for (JsonNode line : lines) {
                String productId = productIdToFill(line);
                if (productId != null) {
                    ids.add(productId);
                }
            }
        }
        return ids;
    }

    /**
     * {@code itemsJson} with the empty snapshots filled; the same string when nothing was filled
     * (no cost known, or not a list of lines), so such a sale is stored byte for byte as sent.
     */
    public static String stamp(String itemsJson, Map<String, Long> costs) {
        ArrayNode lines = lines(itemsJson);
        if (lines == null || costs.isEmpty()) {
            return itemsJson;
        }
        ArrayNode filled = fill(lines, costs);
        if (filled.equals(lines)) {
            return itemsJson;
        }
        try {
            return JSON.writeValueAsString(filled);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The snapshots a stored sale holds, by productId: the costs it was stamped with. Stamping
     * the pushed lines with them again gives the stored lines, so a retried push still matches.
     */
    public static Map<String, Long> snapshots(String itemsJson) {
        Map<String, Long> out = new HashMap<>();
        ArrayNode lines = lines(itemsJson);
        if (lines != null) {
            for (JsonNode line : lines) {
                JsonNode id = line.get(PRODUCT_ID);
                Long cost = cost(line.get(SNAPSHOT));
                if (id != null && id.isTextual() && cost != null) {
                    out.putIfAbsent(id.asText(), cost);
                }
            }
        }
        return out;
    }

    /** A stored item cost as a snapshot: a whole, non-negative number of pesewas, else null (unknown). */
    public static Long cost(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) {
            return null;
        }
        return value.asLong();
    }

    /** The line's productId when the line is an item line whose snapshot is empty, else null. */
    private static String productIdToFill(JsonNode line) {
        if (!line.isObject()) {
            return null;
        }
        JsonNode id = line.get(PRODUCT_ID);
        if (id == null || !id.isTextual() || id.asText().isEmpty()) {
            return null;
        }
        for (var it = line.fields(); it.hasNext();) {
            var entry = it.next();
            if (OwnerOnly.isOneOf(SNAPSHOT_SPELLINGS, entry.getKey()) && !entry.getValue().isNull()) {
                return null;
            }
        }
        return id.asText();
    }

    /** The parsed lines, or null when {@code itemsJson} is not a JSON array. */
    private static ArrayNode lines(String itemsJson) {
        try {
            JsonNode parsed = JSON.readTree(itemsJson);
            return parsed != null && parsed.isArray() ? (ArrayNode) parsed : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
