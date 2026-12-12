package com.storekeeper.api.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.Set;

/**
 * Data a salesperson device never receives on pull (target-data-model.md section 14).
 * This is the only list; {@link SyncService#pull} applies it through the methods below.
 *
 * <ul>
 *   <li>Product cost price, in both spellings ({@code cost_price_pesewas} as the app stores
 *       it, {@code costPricePesewas} in case a client sends camelCase).</li>
 *   <li>The cost snapshot {@code cost_at_sale_pesewas} on every line of a transaction's
 *       {@code items_json} (a JSON string: parsed, the key removed, written back).</li>
 *   <li>Stock events' {@code unitCostPesewas}.</li>
 *   <li>The shop's Paystack payout number and network. The MoMo receiving number and
 *       network stay visible: a salesperson needs them to take a payment.</li>
 *   <li>{@code attentionAck} events, as a whole.</li>
 *   <li>Transactions of kind {@code expense} and {@code supplier_payment}, and {@code supplier}
 *       things, as a whole.</li>
 * </ul>
 *
 * <p>A salesperson's own sale lines therefore come back without cost; the owner's device
 * estimates profit for such lines from the product's current cost.
 */
public final class OwnerOnly {

    public static final Map<String, Set<String>> THING_FIELDS = Map.of(
            "product", Set.of("cost_price_pesewas", "costPricePesewas"),
            "shop", Set.of("paystackPayoutNumber", "paystackPayoutNetwork"));

    /** Top-level payload fields per event type. */
    public static final Map<String, Set<String>> EVENT_FIELDS = Map.of(
            "stockEvent", Set.of("unitCostPesewas"));

    /** Event payload field that holds the sale lines as a JSON string. */
    public static final String ITEMS_JSON = "items_json";

    /** Keys removed from every line inside {@link #ITEMS_JSON}, per event type. */
    public static final Map<String, Set<String>> LINE_FIELDS = Map.of(
            "transaction", Set.of("cost_at_sale_pesewas"));

    /** Thing kinds a salesperson never receives. */
    public static final Set<String> THING_KINDS = Set.of("supplier");

    public static final Set<String> EVENT_TYPES = Set.of("attentionAck");

    /**
     * Transaction kinds (the payload's {@code type}) a salesperson never receives: money spent,
     * stock on credit and supplier payments (audit S-4). The cursor still moves past them.
     */
    public static final Set<String> TRANSACTION_TYPES = Set.of("expense", "supplier_payment");

    private static final ObjectMapper JSON = new ObjectMapper();

    private OwnerOnly() {
    }

    public static Set<String> thingFields(String kind) {
        return THING_FIELDS.getOrDefault(kind, Set.of());
    }

    public static boolean salespersonSeesEvent(String type, JsonNode payload) {
        if (EVENT_TYPES.contains(type)) {
            return false;
        }
        return !type.equals("transaction") || !TRANSACTION_TYPES.contains(payload.path("type").asText());
    }

    public static boolean salespersonSeesThing(String kind) {
        return !THING_KINDS.contains(kind);
    }

    /** A change to an owner-only field; null counts too, because it would clear the owner's value. */
    static boolean thingWritesOwnerOnly(String kind, ObjectNode changes) {
        return thingFields(kind).stream().anyMatch(changes::has);
    }

    /**
     * A value in an owner-only field, also inside {@code items_json}. Null is not a value: a
     * salesperson's phone does not know the cost and sends {@code cost_at_sale_pesewas: null}.
     */
    static boolean eventWritesOwnerOnly(String type, ObjectNode payload) {
        if (EVENT_FIELDS.getOrDefault(type, Set.of()).stream().anyMatch(payload::hasNonNull)) {
            return true;
        }
        Set<String> lineFields = LINE_FIELDS.getOrDefault(type, Set.of());
        JsonNode items = payload.get(ITEMS_JSON);
        if (lineFields.isEmpty() || items == null || items.isNull()) {
            return false;
        }
        try {
            for (JsonNode line : JSON.readTree(items.asText())) {
                if (lineFields.stream().anyMatch(line::hasNonNull)) {
                    return true;
                }
            }
            return false;
        } catch (JsonProcessingException e) {
            return true; // not a readable list of lines: fail closed
        }
    }

    /** Removes owner-only fields from a thing's data and field clock, in place. */
    public static void hideThingFields(String kind, ObjectNode data, ObjectNode fieldClock) {
        data.remove(thingFields(kind));
        fieldClock.remove(thingFields(kind));
    }

    /** Removes owner-only fields from an event payload, in place, including inside {@code items_json}. */
    public static void hideEventFields(String type, ObjectNode payload) {
        payload.remove(EVENT_FIELDS.getOrDefault(type, Set.of()));
        Set<String> lineFields = LINE_FIELDS.getOrDefault(type, Set.of());
        JsonNode items = payload.get(ITEMS_JSON);
        if (lineFields.isEmpty() || items == null || items.isNull()) {
            return;
        }
        String hidden = items.isTextual() ? hideLineFields(items.asText(), lineFields) : null;
        if (hidden == null) {
            payload.remove(ITEMS_JSON); // not a readable list of lines: fail closed
        } else {
            payload.put(ITEMS_JSON, hidden);
        }
    }

    /**
     * The lines string without {@code keys}; the original string when no line has any of
     * them, so a cost-free sale comes back byte for byte. Null if it is not a JSON array.
     */
    static String hideLineFields(String itemsJson, Set<String> keys) {
        JsonNode lines;
        try {
            lines = JSON.readTree(itemsJson);
        } catch (JsonProcessingException e) {
            return null;
        }
        if (lines == null || !lines.isArray()) {
            return null;
        }
        boolean changed = false;
        for (JsonNode line : lines) {
            if (line.isObject()) {
                for (String key : keys) {
                    changed |= ((ObjectNode) line).remove(key) != null;
                }
            }
        }
        if (!changed) {
            return itemsJson;
        }
        try {
            return JSON.writeValueAsString(lines);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
