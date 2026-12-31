package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Role;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Which capability each pushed record needs, and so what each role may push. This is the only
 * place that decides it (mapping decided 5 Dec 2026, contract/README.md "Capabilities").
 *
 * <p>A record needs one or more capabilities, worked out from its kind and content: a sale that
 * takes money back is a correction ({@code correct_debts}), not a sale. An owner may push any record,
 * a salesperson one that needs only their capabilities, a viewer none (their push is refused as a
 * whole before this is asked). A record no capability
 * covers (an unknown transaction type) needs none: the owner may push it, as before, and a
 * salesperson may not. On top of that, a salesperson never writes a field in {@link OwnerOnly},
 * also where the record's capability is theirs (a sale line cost belongs to {@code sell} for an
 * owner only).
 *
 * <p>Amount signs are checked so that a correction cannot be sent under an allowed kind, such as
 * a "payment" that adds to a debt.
 */
public final class RolePermissions {

    public static final String OWNER_ONLY = "owner_only";

    /** A sale: never takes money back, and only adds to what a customer owes. */
    private static final Predicate<JsonNode> SALE = p ->
            sign(p, "amountPesewas") >= 0 && sign(p, "total_amount") >= 0 && sign(p, "signedAmountPesewas") >= 0;

    /** Money from a customer: never negative, and only takes away from what they owe. */
    private static final Predicate<JsonNode> MONEY_IN = p ->
            sign(p, "amountPesewas") >= 0 && sign(p, "total_amount") >= 0 && sign(p, "signedAmountPesewas") <= 0;

    /** Stock arrived: adds stock. */
    private static final Predicate<JsonNode> STOCK_ARRIVED = p ->
            p.path("kind").asText().equals("in") && sign(p, "signedQuantityMilli") > 0;

    /** Payload fields that mark an event as reversing another. */
    private static final String[] REVERSAL_FIELDS = {"reversalOf", "reversalOfTransactionId", "reversalOfCollectionId"};

    /**
     * A record kind: every capability it can need ({@code possible}) and the ones a given body
     * needs. A transaction is listed by the {@code type} in its payload.
     */
    record Kind(Set<Capability> possible, Function<JsonNode, Set<Capability>> needs) {
        static Kind always(Capability c) {
            return new Kind(Set.of(c), body -> Set.of(c));
        }

        static Kind when(Predicate<JsonNode> rule, Capability ok, Capability otherwise) {
            return new Kind(Set.of(ok, otherwise), body -> Set.of(rule.test(body) ? ok : otherwise));
        }
    }

    private static final Kind SALE_KIND = Kind.when(SALE, Capability.SELL, Capability.CORRECT_DEBTS);
    private static final Kind MONEY_IN_KIND = Kind.when(MONEY_IN, Capability.TAKE_DEBT_PAYMENT, Capability.CORRECT_DEBTS);

    /** Every record kind a capability covers. Not listed: needs no capability, so owner only. */
    static final Map<String, Kind> KINDS = Map.ofEntries(
            Map.entry("event/transaction/sale", SALE_KIND),
            Map.entry("event/transaction/installment_sale", SALE_KIND),
            Map.entry("event/transaction/installment_addon", SALE_KIND),
            Map.entry("event/transaction/income", MONEY_IN_KIND),
            Map.entry("event/payment", MONEY_IN_KIND),
            Map.entry("event/transaction/manual_debt", Kind.always(Capability.ADD_MANUAL_DEBT)),
            Map.entry("event/transaction/debt_adjustment", Kind.always(Capability.CORRECT_DEBTS)),
            Map.entry("event/transaction/income_reversal", Kind.always(Capability.CORRECT_DEBTS)),
            Map.entry("event/transaction/expense", Kind.always(Capability.RECORD_EXPENSES)),
            Map.entry("event/transaction/supplier_payment", Kind.always(Capability.RECORD_EXPENSES)),
            Map.entry("event/transaction/" + PushRecords.RETURN, Kind.always(Capability.RECORD_RETURNS)),
            Map.entry("event/transaction/" + PushRecords.RETURN_UNDO, Kind.always(Capability.UNDO_RETURNS)),
            Map.entry("event/reminder", Kind.always(Capability.VIEW_OWED)),
            // The capability of the record it signs (the payload is checked before this).
            Map.entry("event/signature", new Kind(Set.of(Capability.SELL, Capability.MANAGE_CUSTOMERS),
                    p -> Set.of(p.path("targetType").asText().equals("debt")
                            ? Capability.MANAGE_CUSTOMERS : Capability.SELL))),
            Map.entry("event/stockEvent", new Kind(
                    Set.of(Capability.RECEIVE_STOCK, Capability.SET_COSTS, Capability.COUNT_STOCK),
                    RolePermissions::stockNeeds)),
            Map.entry("event/attentionAck", Kind.always(Capability.ACKNOWLEDGE_ATTENTION)),
            Map.entry("thing/customer", new Kind(Set.of(Capability.MANAGE_CUSTOMERS, Capability.DELETE_RECORDS),
                    c -> thingNeeds(c, Capability.MANAGE_CUSTOMERS, Set.of()))),
            Map.entry("thing/debt", new Kind(Set.of(Capability.MANAGE_CUSTOMERS, Capability.DELETE_RECORDS),
                    c -> thingNeeds(c, Capability.MANAGE_CUSTOMERS, Set.of()))),
            Map.entry("thing/product", new Kind(
                    Set.of(Capability.EDIT_ITEMS, Capability.SET_COSTS, Capability.DELETE_RECORDS),
                    c -> thingNeeds(c, Capability.EDIT_ITEMS, OwnerOnly.thingFields("product")))),
            Map.entry("thing/supplier", Kind.always(Capability.RECORD_EXPENSES)),
            Map.entry("thing/shop", Kind.always(Capability.CHANGE_SHOP_SETTINGS)),
            Map.entry("thing/" + PriceLevels.LEVEL, Kind.always(Capability.MANAGE_PRICE_LEVELS)),
            Map.entry("thing/" + PriceLevels.ITEM_PRICE, Kind.always(Capability.MANAGE_PRICE_LEVELS)));

    /**
     * Record kinds a salesperson may push (when the body needs only their capabilities): those
     * that can need one of {@link Capability#SALESPERSON}.
     */
    static final Map<String, Set<Capability>> SALESPERSON = KINDS.entrySet().stream()
            .filter(e -> e.getValue().possible().stream().anyMatch(Capability.SALESPERSON::contains))
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> e.getValue().possible()));

    private RolePermissions() {
    }

    public static boolean mayPushEvent(Role role, String type, UUID reversalOf, ObjectNode payload) {
        return switch (role) {
            case OWNER -> true;
            case SALESPERSON -> salespersonHas(neededForEvent(type, reversalOf, payload))
                    && !OwnerOnly.eventWritesOwnerOnly(type, payload);
            case VIEWER -> false; // also a reminder, although view_owed covers it
        };
    }

    public static boolean mayPushThing(Role role, String kind, ObjectNode changes) {
        return switch (role) {
            case OWNER -> true;
            case SALESPERSON -> salespersonHas(neededForThing(kind, changes))
                    && !OwnerOnly.thingWritesOwnerOnly(kind, changes);
            case VIEWER -> false;
        };
    }

    /** Additional owner-only changes determined from the stored record, before merging clocks. */
    static boolean mayChangeStoredThing(Role role, String kind, ObjectNode changes, ThingMerge.State current) {
        return switch (role) {
            case OWNER -> true;
            case SALESPERSON -> current == null || salespersonMayChange(kind, changes, current);
            case VIEWER -> false;
        };
    }

    private static boolean salespersonMayChange(String kind, ObjectNode changes, ThingMerge.State current) {
        boolean debt = kind.equals("debt");
        if ((debt || kind.equals("customer")) && current.deletedAt() != null
                && changes.path(ThingMerge.DELETED_AT).isNull()) {
            return false;
        }
        String customerId = "customerId";
        if (!debt || !changes.has(customerId)) {
            return true;
        }
        return changes.hasNonNull(customerId)
                ? changes.get(customerId).equals(current.fields().get(customerId))
                : !current.fields().hasNonNull(customerId);
    }

    /** A salesperson may push what their capabilities cover, and never an uncovered kind. */
    private static boolean salespersonHas(Set<Capability> needed) {
        return !needed.isEmpty() && Capability.SALESPERSON.containsAll(needed);
    }

    /**
     * What an event needs; empty when no capability covers it. Any event that reverses another is a
     * correction, but a return and its undo are never one: they have rights of their own, and
     * {@link PushRecords} refuses one that carries a reversal field.
     */
    public static Set<Capability> neededForEvent(String type, UUID reversalOf, ObjectNode payload) {
        if (!PushRecords.isReturnKind(type, payload) && reverses(reversalOf, payload)) {
            return Set.of(Capability.CORRECT_DEBTS);
        }
        String kind =type.equals("transaction") ? "event/transaction/" + payload.path("type").asText() : "event/" + type;
        return needed(kind, payload);
    }

    /** True when the event reverses another, by its envelope or by a field of its payload. */
    static boolean reverses(UUID reversalOf, ObjectNode payload) {
        return reversalOf != null || Arrays.stream(REVERSAL_FIELDS).anyMatch(payload::hasNonNull);
    }

    /** What a thing change needs; empty when no capability covers it. */
    public static Set<Capability> neededForThing(String kind, ObjectNode changes) {
        return needed("thing/" + kind, changes);
    }

    private static Set<Capability> needed(String kind, JsonNode body) {
        Kind k = KINDS.get(kind);
        return k == null ? Set.of() : k.needs().apply(body);
    }

    /** Stock arrived without a cost: receive_stock. A cost: set_costs. Any other stock change: count_stock. */
    private static Set<Capability> stockNeeds(JsonNode p) {
        boolean cost = OwnerOnly.EVENT_FIELDS.get("stockEvent").stream().anyMatch(p::hasNonNull);
        if (STOCK_ARRIVED.test(p)) {
            return Set.of(cost ? Capability.SET_COSTS : Capability.RECEIVE_STOCK);
        }
        return cost ? Set.of(Capability.COUNT_STOCK, Capability.SET_COSTS) : Set.of(Capability.COUNT_STOCK);
    }

    /**
     * A thing change: {@code delete_records} when it sets {@code deletedAt}, {@code set_costs} when it
     * touches a cost field (null too: it clears the cost), and {@code edit} for any other field or
     * an empty change. A change that does several needs each.
     */
    private static Set<Capability> thingNeeds(JsonNode changes, Capability edit, Set<String> costFields) {
        EnumSet<Capability> out = EnumSet.noneOf(Capability.class);
        for (Iterator<String> it = changes.fieldNames(); it.hasNext();) {
            String f = it.next();
            if (f.equals(ThingMerge.DELETED_AT)) {
                if (changes.hasNonNull(f)) {
                    out.add(Capability.DELETE_RECORDS);
                } else {
                    out.add(edit); // An attempted revival of a stored tombstone is checked at merge time.
                }
            } else if (costFields.contains(f)) {
                out.add(Capability.SET_COSTS);
            } else {
                out.add(edit);
            }
        }
        if (out.isEmpty()) {
            out.add(edit);
        }
        return Set.copyOf(out);
    }

    /** -1, 0 or 1; 0 when the field is missing or not a whole number. */
    private static int sign(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isIntegralNumber() ? v.bigIntegerValue().signum() : 0;
    }
}
