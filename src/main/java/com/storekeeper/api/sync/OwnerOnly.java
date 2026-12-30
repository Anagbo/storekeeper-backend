package com.storekeeper.api.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import java.util.ArrayList;
import java.util.List;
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
 * <p>A viewer receives all of it but the payout number and network, and the costs (the first three, and
 * the prices in an expense's lines, {@link #EXPENSE_LINE_COSTS}) only while the owner lets them see
 * profit: {@link Sight}.
 *
 * <p>A salesperson's own sale lines therefore come back without cost. The owner pulls them with
 * the item cost the server held when it first received the sale ({@link SaleCostStamp}); a line
 * whose item had no cost then stays without one, and the owner's device uses the current cost.
 */
public final class OwnerOnly {

    /** Thing fields that hold a cost. With {@link #EVENT_FIELDS} and {@link #LINE_FIELDS}, every cost there is. */
    private static final Map<String, Set<String>> THING_COSTS = Map.of(
            "product", Set.of("cost_price_pesewas", "costPricePesewas"));

    /** Where the shop's Paystack money is paid out: only the owner's. */
    private static final Map<String, Set<String>> PAYOUT = Map.of(
            "shop", Set.of("paystackPayoutNumber", "paystackPayoutNetwork"));

    public static final Map<String, Set<String>> THING_FIELDS = Map.of(
            "product", THING_COSTS.get("product"),
            "shop", PAYOUT.get("shop"));

    /** Top-level payload fields per event type. All of them are costs. */
    public static final Map<String, Set<String>> EVENT_FIELDS = Map.of(
            "stockEvent", Set.of("unitCostPesewas"));

    /** Event payload field that holds the sale lines as a JSON string. */
    public static final String ITEMS_JSON = "items_json";

    /** Keys removed from every line inside {@link #ITEMS_JSON}, per event type. All of them are costs. */
    public static final Map<String, Set<String>> LINE_FIELDS = Map.of(
            "transaction", Set.of("cost_at_sale_pesewas"));

    /**
     * The same for the lines of an {@code expense}: there the price for one and the line's total are what
     * the shop paid, so they are costs too. In a sale's lines they are the selling price. Only for hiding
     * on pull (a viewer whose switch is off; a salesperson gets no expense at all): what may be pushed is
     * {@link #LINE_FIELDS}. The expense's own total is no cost: money spent stays complete.
     */
    static final Set<String> EXPENSE_LINE_COSTS = Set.of("cost_at_sale_pesewas", "unitPricePesewas", "total_amount");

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

    // ---- what pull gives each person

    /**
     * Who is pulling, and whether costs are for their eyes. Costs are one matter and the same fields for
     * everybody ({@link #THING_COSTS}, {@link #EVENT_FIELDS}, {@link #LINE_FIELDS}); this is the one place
     * that says who sees them.
     */
    record Sight(Role role, boolean costs) {

        /** {@code viewerSeesProfit}: the owner's switch for this viewer, read now; nobody else has one. */
        static Sight of(Role role, boolean viewerSeesProfit) {
            return new Sight(role, switch (role) {
                case OWNER -> true;
                case SALESPERSON -> false;
                case VIEWER -> viewerSeesProfit;
            });
        }
    }

    /** Expenses, supplier payments and suppliers are no costs: a viewer gets them with or without the switch. */
    static boolean seesEvent(Sight sight, String type, JsonNode payload) {
        return switch (sight.role()) {
            case OWNER, VIEWER -> true;
            case SALESPERSON -> salespersonSeesEvent(type, payload);
        };
    }

    static boolean seesThing(Sight sight, String kind) {
        return switch (sight.role()) {
            case OWNER, VIEWER -> true;
            case SALESPERSON -> salespersonSeesThing(kind);
        };
    }

    /** Removes what the person may not see from an event's payload, in place. */
    static void hideInEvent(Sight sight, String type, ObjectNode payload) {
        if (!sight.costs()) {
            hideEventFields(type, payload);
        }
    }

    /** Removes what the person may not see from a thing's data and field clock, in place. */
    static void hideInThing(Sight sight, String kind, ObjectNode data, ObjectNode fieldClock) {
        if (!sight.costs()) {
            hide(THING_COSTS.getOrDefault(kind, Set.of()), data, fieldClock);
        }
        if (sight.role() != Role.OWNER) {
            hide(PAYOUT.getOrDefault(kind, Set.of()), data, fieldClock);
        }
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

    /**
     * A field name without case, underscores or dashes, so {@code unit_cost_pesewas},
     * {@code UnitCostPesewas} and {@code unit-cost-pesewas} are one name (audit S-17). Every
     * owner-only comparison below goes through it.
     */
    static String normalised(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "");
    }

    /** True when {@code name} is one of {@code fields} in any spelling. */
    static boolean isOneOf(Set<String> fields, String name) {
        String wanted = normalised(name);
        return fields.stream().anyMatch(f -> normalised(f).equals(wanted));
    }

    /** The keys of {@code node} that are one of {@code fields} in any spelling. */
    private static List<String> keysOf(Set<String> fields, ObjectNode node) {
        List<String> found = new ArrayList<>();
        node.fieldNames().forEachRemaining(k -> {
            if (isOneOf(fields, k)) {
                found.add(k);
            }
        });
        return found;
    }

    /** A change to an owner-only field; null counts too, because it would clear the owner's value. */
    static boolean thingWritesOwnerOnly(String kind, ObjectNode changes) {
        return !keysOf(thingFields(kind), changes).isEmpty();
    }

    /**
     * A value in an owner-only field, also inside {@code items_json}. Null is not a value: a
     * salesperson's phone does not know the cost and sends {@code cost_at_sale_pesewas: null}.
     */
    static boolean eventWritesOwnerOnly(String type, ObjectNode payload) {
        if (keysOf(EVENT_FIELDS.getOrDefault(type, Set.of()), payload).stream().anyMatch(payload::hasNonNull)) {
            return true;
        }
        Set<String> lineFields = LINE_FIELDS.getOrDefault(type, Set.of());
        JsonNode items = payload.get(ITEMS_JSON);
        if (lineFields.isEmpty() || items == null || items.isNull()) {
            return false;
        }
        try {
            for (JsonNode line : JSON.readTree(items.asText())) {
                if (line.isObject() && keysOf(lineFields, (ObjectNode) line).stream().anyMatch(line::hasNonNull)) {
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
        hide(thingFields(kind), data, fieldClock);
    }

    private static void hide(Set<String> fields, ObjectNode data, ObjectNode fieldClock) {
        if (!fields.isEmpty()) {
            data.remove(keysOf(fields, data));
            fieldClock.remove(keysOf(fields, fieldClock));
        }
    }

    /** What is taken out of the lines of this event for someone who sees no costs. */
    private static Set<String> hiddenLineFields(String type, JsonNode payload) {
        return type.equals("transaction") && payload.path("type").asText().equals("expense")
                ? EXPENSE_LINE_COSTS : LINE_FIELDS.getOrDefault(type, Set.of());
    }

    /** Removes owner-only fields from an event payload, in place, including inside {@code items_json}. */
    public static void hideEventFields(String type, ObjectNode payload) {
        payload.remove(keysOf(EVENT_FIELDS.getOrDefault(type, Set.of()), payload));
        Set<String> lineFields = hiddenLineFields(type, payload);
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
                for (String key : keysOf(keys, (ObjectNode) line)) {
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
