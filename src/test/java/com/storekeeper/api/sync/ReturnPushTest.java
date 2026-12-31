package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * A return and the undo of one (contract/README.md, "Returns"): who may push them, their shape, and
 * that a retry, a restore and every role's pull keep them as sent.
 */
@QuarkusTest
class ReturnPushTest {

    static final String RETURN = "events/transaction-return.json";
    static final String UNDO = "events/transaction-return-undo.json";

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final UUID staff = UUID.randomUUID();
    final String ownerToken = TestTokens.token(owner, Role.OWNER, shop);
    final String staffToken = TestTokens.token(staff, Role.SALESPERSON, shop);

    // ---- who may push

    @Test
    void theOwnerPushesAReturnAndItsUndo() {
        assertAccepted(push(ownerToken, List.of(ret(owner), undo(owner))), 2);
    }

    @Test
    void aSalespersonMayPushAReturnButNotItsUndo() {
        assertAccepted(push(staffToken, List.of(ret(staff))), 1);
        assertEquals(List.of("owner_only"), reasons(push(staffToken, List.of(undo(staff)))));
    }

    @Test
    void aViewerPushesNeither() {
        UUID viewer = UUID.randomUUID();
        String token = TestTokens.token(viewer, Role.VIEWER, shop);
        for (ObjectNode e : List.of(ret(viewer), undo(viewer))) {
            given().auth().oauth2(token).contentType(ContentType.JSON)
                    .body(Fixtures.batch(shop, device, List.of(e), List.of()).toString())
                    .post("/v1/sync/push").then().statusCode(403).body("error", equalTo("view_only"));
        }
    }

    @Test
    void theFreePlanTakesBoth() {
        TestPlans.put(owner, "free");
        assertAccepted(push(ownerToken, List.of(ret(owner), undo(owner))), 2);
        assertAccepted(push(staffToken, List.of(ret(staff))), 1);
    }

    @Test
    void aPlanWithoutTheRightsRefusesThem() {
        TestPlans.give(owner, TestPlans.allBut(Capability.RECORD_RETURNS, Capability.UNDO_RETURNS), "{}");
        assertEquals(List.of("not_in_plan", "not_in_plan"),
                reasons(push(ownerToken, List.of(ret(owner), undo(owner)))));
    }

    @Test
    void theReversalRuleNeverAppliesToAReturnOrItsUndo() {
        UUID other = UUID.randomUUID();
        for (String kind : List.of("return", "return_undo")) {
            ObjectNode payload = Fixtures.JSON.createObjectNode().put("type", kind)
                    .put("reversalOfTransactionId", other.toString());
            Capability own = kind.equals("return") ? Capability.RECORD_RETURNS : Capability.UNDO_RETURNS;
            assertEquals(Set.of(own), RolePermissions.neededForEvent("transaction", other, payload));
        }
    }

    // ---- accepted shapes

    @Test
    void aLineWithoutAnItemNeedsNoDestinationAndNoDebtNeedsNoCustomer() {
        ObjectNode e = ret(owner);
        ObjectNode p = payload(e);
        lines(p, l -> {
            ((ObjectNode) l.get(0)).putNull("productId").remove("destination");
            l.addObject().put("lineIndex", 1).put("quantityMilli", 500).put("refundPesewas", 0)
                    .put("destination", "damaged").put("productId", UUID.randomUUID().toString());
        });
        p.remove(List.of("customerId", "debtId"));
        p.put("offDebtPesewas", 0).put("signedAmountPesewas", 0).put("paidBackPesewas", 1200)
                .put("paidBackMethod", "momo");
        assertAccepted(push(staffToken, List.of(e.put("actorId", staff.toString()))), 1);
    }

    @Test
    void allOffTheDebtNeedsNoMethod() {
        assertEquals(List.of(), reasonsFor(p -> {
            p.put("offDebtPesewas", 1200).put("signedAmountPesewas", -1200).put("paidBackPesewas", 0);
            p.remove("paidBackMethod");
        }));
    }

    @Test
    void twoHundredLinesAreAccepted() {
        assertEquals(List.of(), reasonsFor(p -> lines(p, l -> fill(l, 200))));
    }

    @Test
    void soldByIsAllowedOnBoth() {
        for (ObjectNode e : List.of(ret(owner), undo(owner))) {
            assertAccepted(push(ownerToken, List.of(e.put("soldBy", owner.toString()))), 1);
        }
        // A stranger is refused for who they are, not for the field being there.
        for (ObjectNode e : List.of(ret(owner), undo(owner))) {
            assertEquals(List.of("invalid_soldBy"),
                    reasons(push(ownerToken, List.of(e.put("soldBy", UUID.randomUUID().toString())))));
        }
    }

    // ---- shape of a return

    /** The app's own total of the two: it may be left out, and is never checked against them. */
    @Test
    void amountPesewasMayBeSentOrLeftOut() {
        ObjectNode sent = payload(ret(owner));
        assertEquals(sent.get("offDebtPesewas").asLong() + sent.get("paidBackPesewas").asLong(),
                sent.path("amountPesewas").asLong(), "the fixture's is right");
        assertEquals(List.of(), reasonsFor(p -> { }));
        assertEquals(List.of(), reasonsFor(p -> p.remove("amountPesewas")));
        assertEquals(List.of(), reasonsFor(p -> p.put("amountPesewas", 1)));
    }

    @Test
    void amountPesewasSentIsAWholeNumberNotBelowZero() {
        refused("invalid", p -> p.put("amountPesewas", -1200), p -> p.putNull("amountPesewas"));
        refused("non_integer_money", p -> p.put("amountPesewas", "1200"), p -> p.put("amountPesewas", 1200.5));
    }

    @Test
    void saleIdIsAUuid() {
        refused("invalid", p -> p.remove("saleId"), p -> p.put("saleId", "sale 1"), p -> p.put("saleId", 1));
    }

    @Test
    void linesJsonIsAStringHoldingAList() {
        refused("invalid", p -> p.remove("lines_json"), p -> p.put("lines_json", "not json"),
                p -> p.put("lines_json", "{}"), p -> p.putArray("lines_json"));
    }

    @Test
    void thereAreOneToTwoHundredLines() {
        refused("invalid", p -> {
            lines(p, ArrayNode::removeAll);
            p.put("offDebtPesewas", 0).put("signedAmountPesewas", 0).put("paidBackPesewas", 0);
        }, p -> lines(p, l -> fill(l, 201)));
    }

    @Test
    void aLineIsAnObject() {
        refused("invalid", p -> lines(p, l -> l.add(1)));
    }

    @Test
    void lineIndexIsAWholeNumberFromZero() {
        refused("invalid", line(l -> l.remove("lineIndex")), line(l -> l.put("lineIndex", -1)),
                line(l -> l.put("lineIndex", 0.5)), line(l -> l.put("lineIndex", "0")));
    }

    @Test
    void productIdIsAUuidOrNull() {
        refused("invalid", line(l -> l.put("productId", "p1")), line(l -> l.put("productId", 7)));
    }

    @Test
    void quantityMilliIsAWholeNumberAboveZero() {
        refused("invalid_quantity", line(l -> l.remove("quantityMilli")), line(l -> l.put("quantityMilli", 0)),
                line(l -> l.put("quantityMilli", -1)), line(l -> l.put("quantityMilli", 1.5)),
                line(l -> l.put("quantityMilli", PushRecords.MAX_QUANTITY_MILLI + 1)));
    }

    @Test
    void refundPesewasIsThereAndNotNegative() {
        refused("invalid", line(l -> l.remove("refundPesewas")), line(l -> l.putNull("refundPesewas")),
                line(l -> l.put("refundPesewas", -1)),
                line(l -> l.put("refundPesewas", PushRecords.MAX_MONEY_PESEWAS + 1)));
        refused("non_integer_money", line(l -> l.put("refundPesewas", 1200.5)),
                line(l -> l.put("refundPesewas", "1200")));
    }

    @Test
    void destinationIsShelfOrDamagedAndAnItemNeedsOne() {
        refused("invalid", line(l -> l.remove("destination")), line(l -> l.putNull("destination")),
                line(l -> l.put("destination", "bin")),
                line(l -> l.putNull("productId").put("destination", "bin")));
    }

    @Test
    void offDebtPesewasIsThereAndNotNegative() {
        refused("invalid", p -> p.remove("offDebtPesewas"),
                p -> p.put("offDebtPesewas", -700).put("signedAmountPesewas", 700).put("paidBackPesewas", 1900));
        refused("non_integer_money", p -> p.put("offDebtPesewas", 700.5));
    }

    @Test
    void paidBackPesewasIsThereAndNotNegative() {
        refused("invalid", p -> p.remove("paidBackPesewas"),
                p -> p.put("paidBackPesewas", -500).put("offDebtPesewas", 1700).put("signedAmountPesewas", -1700));
        refused("non_integer_money", p -> p.put("paidBackPesewas", 500.5));
    }

    @Test
    void paidBackMethodIsCashOrMomoAndNeededWithMoney() {
        refused("invalid", p -> p.remove("paidBackMethod"), p -> p.putNull("paidBackMethod"),
                p -> p.put("paidBackMethod", "card"),
                p -> p.put("offDebtPesewas", 1200).put("signedAmountPesewas", -1200).put("paidBackPesewas", 0)
                        .put("paidBackMethod", "card"));
    }

    @Test
    void aDebtNeedsItsCustomerAndDebtId() {
        refused("invalid", p -> p.remove("customerId"), p -> p.remove("debtId"), p -> p.put("customerId", "Ama"),
                p -> p.putNull("debtId"));
    }

    @Test
    void signedAmountPesewasIsMinusTheOffDebt() {
        refused("invalid", p -> p.remove("signedAmountPesewas"), p -> p.put("signedAmountPesewas", 700),
                p -> p.put("signedAmountPesewas", -699), p -> p.put("signedAmountPesewas", 0));
    }

    @Test
    void theLineRefundsAddUpToTheDebtAndTheMoneyPaidBack() {
        refused("invalid", p -> p.put("paidBackPesewas", 499), p -> p.put("paidBackPesewas", 501),
                line(l -> l.put("refundPesewas", 1300)), line(l -> l.put("refundPesewas", 0)));
    }

    @Test
    void aReturnCarriesNoCost() {
        refused("invalid", p -> p.put("cost_at_sale_pesewas", 900), p -> p.putNull("unitCostPesewas"),
                p -> p.putObject("extra").put("totalCost", 1),
                p -> p.put("items_json", "[{\"cost_at_sale_pesewas\":900}]"),
                line(l -> l.put("cost_at_sale_pesewas", 900)), line(l -> l.putNull("Cost")));
    }

    @Test
    void aNulInALineIsInvalid() {
        refused("invalid", line(l -> l.put("note", "a\u0000b")));
    }

    // ---- shape of an undo

    @Test
    void anUndoNamesItsReturnAndSaleAndNothingElse() {
        List<Consumer<ObjectNode>> bad = List.of(p -> p.remove("returnId"), p -> p.put("returnId", "r1"),
                p -> p.remove("saleId"), p -> p.put("saleId", "s1"), p -> p.put("signedAmountPesewas", 700),
                p -> p.put("note", "x"), p -> p.put("costPesewas", 1));
        for (Consumer<ObjectNode> change : bad) {
            ObjectNode e = undo(owner);
            change.accept(payload(e));
            assertEquals(List.of("invalid"), reasons(push(ownerToken, List.of(e))), payload(e).toString());
        }
    }

    // ---- never a reversal

    @Test
    void aReversalFieldIsRefusedOnBothKindsForEveryone() {
        String other = UUID.randomUUID().toString();
        List<Consumer<ObjectNode>> fields = List.of(e -> e.put("reversalOf", other),
                e -> payload(e).put("reversalOf", other), e -> payload(e).put("reversalOfTransactionId", other),
                e -> payload(e).put("reversalOfCollectionId", other));
        for (Consumer<ObjectNode> field : fields) {
            ObjectNode byOwner = ret(owner);
            ObjectNode undone = undo(owner);
            ObjectNode bySeller = ret(staff);
            List.of(byOwner, undone, bySeller).forEach(field);
            assertEquals(List.of("invalid", "invalid"), reasons(push(ownerToken, List.of(byOwner, undone))));
            assertEquals(List.of("invalid"), reasons(push(staffToken, List.of(bySeller))));
        }
    }

    // ---- the rest of the safe path

    @Test
    void theSameReturnPushedAgainIsAcceptedAgain() {
        for (String token : List.of(ownerToken, staffToken)) {
            ObjectNode e = ret(token.equals(ownerToken) ? owner : staff);
            assertAccepted(push(token, List.of(e)), 1);
            assertAccepted(push(token, List.of(e)), 1);
        }
        ObjectNode undone = undo(owner);
        assertAccepted(push(ownerToken, List.of(undone)), 1);
        assertAccepted(push(ownerToken, List.of(undone)), 1);
        assertEquals(3, pull(ownerToken).get("events").size(), "each is stored once");
    }

    @Test
    void aRestoreTakesThemInAnyOrderAlsoBeforeTheSale() {
        ObjectNode sale = Fixtures.record("events/transaction-credit-sale.json", shop).put("actorId", owner.toString());
        String saleId = sale.get("id").asText();
        ObjectNode back = ret(staff); // made by a salesperson before the wipe
        back.put("soldBy", UUID.randomUUID().toString()); // whom no list knows any more
        payload(back).put("saleId", saleId);
        ObjectNode undone = undo(owner);
        payload(undone).put("saleId", saleId).put("returnId", back.get("id").asText());

        assertAccepted(restore(List.of(undone, back)), 2);
        assertAccepted(restore(List.of(sale)), 1);
        assertAccepted(restore(List.of(back, undone, sale)), 3);
    }

    @Test
    void everyRolePullsThemAsSent() {
        ObjectNode back = ret(owner);
        ObjectNode undone = undo(owner);
        assertAccepted(push(ownerToken, List.of(back, undone)), 2);
        UUID viewer = UUID.randomUUID();
        String viewerToken = TestTokens.token(viewer, Role.VIEWER, shop);

        JsonNode owners = pull(ownerToken);
        assertEquals(2, owners.get("events").size());
        assertEquals(back.get("payload"), owners.at("/events/0/payload"));
        assertEquals(undone.get("payload"), owners.at("/events/1/payload"));
        assertEquals(owners.get("events"), pull(staffToken).get("events"), "salesperson");
        assertEquals(owners.get("events"), pull(viewerToken).get("events"), "viewer");

        given().auth().oauth2(ownerToken).contentType(ContentType.JSON).body("{\"seesProfit\":false}")
                .post("/v1/viewers/" + viewer + "/sees-profit").then().statusCode(204);
        assertEquals(owners.get("events"), pull(viewerToken).get("events"), "viewer who sees no profit");
    }

    @Test
    void anotherUnknownTransactionTypeIsAsBefore() {
        ObjectNode e = ret(owner);
        payload(e).removeAll().put("type", "exchange").put("unitCostPesewas", 1);
        assertAccepted(push(ownerToken, List.of(e)), 1);
        assertEquals(List.of("owner_only"),
                reasons(push(staffToken, List.of(e.deepCopy().put("actorId", staff.toString())))));
        ObjectNode reversing = ret(owner).put("reversalOf", UUID.randomUUID().toString());
        payload(reversing).put("type", "exchange");
        assertAccepted(push(ownerToken, List.of(reversing)), 1);
    }

    // ---- helpers

    private ObjectNode ret(UUID actor) {
        return Fixtures.record(RETURN, shop).put("actorId", actor.toString());
    }

    private ObjectNode undo(UUID actor) {
        return Fixtures.record(UNDO, shop).put("actorId", actor.toString());
    }

    private static ObjectNode payload(ObjectNode event) {
        return (ObjectNode) event.get("payload");
    }

    private static void lines(ObjectNode payload, Consumer<ArrayNode> change) {
        try {
            ArrayNode lines = (ArrayNode) Fixtures.JSON.readTree(payload.get("lines_json").asText());
            change.accept(lines);
            payload.put("lines_json", lines.toString());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A change of the fixture's one line. */
    private static Consumer<ObjectNode> line(Consumer<ObjectNode> change) {
        return p -> lines(p, l -> change.accept((ObjectNode) l.get(0)));
    }

    /** {@code n} lines that refund what the fixture's one line did. */
    private static void fill(ArrayNode lines, int n) {
        for (int i = 1; i < n; i++) {
            lines.addObject().put("lineIndex", i).putNull("productId").put("quantityMilli", 1).put("refundPesewas", 0);
        }
    }

    /** The reasons for the fixture return with {@code change} in its payload, pushed by the owner. */
    private List<String> reasonsFor(Consumer<ObjectNode> change) {
        ObjectNode e = ret(owner);
        change.accept(payload(e));
        return reasons(push(ownerToken, List.of(e)));
    }

    @SafeVarargs
    private void refused(String reason, Consumer<ObjectNode>... changes) {
        List<String> got = new ArrayList<>();
        for (Consumer<ObjectNode> change : changes) {
            got.addAll(reasonsFor(change));
        }
        assertEquals(Collections.nCopies(changes.length, reason), got);
    }

    private JsonNode push(String token, List<ObjectNode> events) {
        return SalespersonPullTest.push(token, Fixtures.batch(shop, device, events, List.of()));
    }

    private JsonNode restore(List<ObjectNode> events) {
        return SalespersonPullTest.push(ownerToken,
                Fixtures.batch(shop, device, events, List.of()).put("restore", true));
    }

    private JsonNode pull(String token) {
        return SalespersonPullTest.json(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", 0).get("/v1/sync/pull").then().statusCode(200).extract().asString());
    }

    private static List<String> reasons(JsonNode res) {
        return res.get("rejected").findValuesAsText("reason");
    }

    private static void assertAccepted(JsonNode res, int n) {
        assertEquals(0, res.get("rejected").size(), res.toString());
        assertEquals(n, res.get("acceptedIds").size(), res.toString());
    }
}
