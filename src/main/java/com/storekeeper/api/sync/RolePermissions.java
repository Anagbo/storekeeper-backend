package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * What each role may push. This is the only place that decides it.
 *
 * <p>An owner may push everything. A salesperson may push only the kinds in {@link #SALESPERSON},
 * and only when the record passes that kind's rule; a kind that is not listed is refused. On top
 * of that, a salesperson never writes a field in {@link OwnerOnly} and never reverses a record.
 *
 * <p>Amount signs are checked so that a correction cannot be sent under an allowed kind, such as
 * a "payment" that adds to a debt.
 */
public final class RolePermissions {

    public static final String OWNER_ONLY = "owner_only";

    private static final Predicate<JsonNode> ANY = body -> true;

    /** A sale: never takes money back, and only adds to what a customer owes. */
    private static final Predicate<JsonNode> SALE = p ->
            sign(p, "amountPesewas") >= 0 && sign(p, "total_amount") >= 0 && sign(p, "signedAmountPesewas") >= 0;

    /** Money from a customer: never negative, and only takes away from what they owe. */
    private static final Predicate<JsonNode> MONEY_IN = p ->
            sign(p, "amountPesewas") >= 0 && sign(p, "total_amount") >= 0 && sign(p, "signedAmountPesewas") <= 0;

    /** Stock arrived: adds stock. (Its cost is an owner-only field.) */
    private static final Predicate<JsonNode> STOCK_ARRIVED = p ->
            p.path("kind").asText().equals("in") && sign(p, "signedQuantityMilli") > 0;

    /** Added or edited, never deleted. */
    private static final Predicate<JsonNode> NOT_DELETED = changes -> !changes.hasNonNull(ThingMerge.DELETED_AT);

    /**
     * Event types and thing kinds a salesperson may push, each with its rule. A transaction is
     * listed by the {@code type} in its payload. Not listed, so refused: transaction
     * {@code manual_debt}, {@code debt_adjustment}, {@code income_reversal}, {@code expense} (money
     * spent, stock on credit) and {@code supplier_payment}; {@code attentionAck}; thing
     * {@code product}, {@code supplier} and {@code shop}.
     */
    static final Map<String, Predicate<JsonNode>> SALESPERSON = Map.ofEntries(
            Map.entry("event/transaction/sale", SALE),
            Map.entry("event/transaction/installment_sale", SALE),
            Map.entry("event/transaction/installment_addon", SALE),
            Map.entry("event/transaction/income", MONEY_IN),
            Map.entry("event/payment", MONEY_IN),
            Map.entry("event/reminder", ANY),
            Map.entry("event/signature", ANY),
            Map.entry("event/stockEvent", STOCK_ARRIVED),
            Map.entry("thing/customer", NOT_DELETED),
            Map.entry("thing/debt", NOT_DELETED));

    private RolePermissions() {
    }

    public static boolean mayPushEvent(Role role, String type, UUID reversalOf, ObjectNode payload) {
        if (role == Role.OWNER) {
            return true;
        }
        String kind = type.equals("transaction") ? "event/transaction/" + payload.path("type").asText() : "event/" + type;
        return listed(kind, payload)
                && reversalOf == null
                && !payload.hasNonNull("reversalOf")
                && !payload.hasNonNull("reversalOfTransactionId")
                && !payload.hasNonNull("reversalOfCollectionId")
                && !OwnerOnly.eventWritesOwnerOnly(type, payload);
    }

    public static boolean mayPushThing(Role role, String kind, ObjectNode changes) {
        return role == Role.OWNER
                || listed("thing/" + kind, changes) && !OwnerOnly.thingWritesOwnerOnly(kind, changes);
    }

    private static boolean listed(String kind, JsonNode body) {
        Predicate<JsonNode> rule = SALESPERSON.get(kind);
        return rule != null && rule.test(body);
    }

    /** -1, 0 or 1; 0 when the field is missing or not a whole number. */
    private static int sign(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isIntegralNumber() ? v.bigIntegerValue().signum() : 0;
    }
}
