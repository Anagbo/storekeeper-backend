package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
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

/** What a salesperson may and may not push; an owner may push all of it. */
@QuarkusTest
class RolePermissionsTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID staff = UUID.randomUUID();

    @Test
    void theSalespersonListIsExactlyThis() {
        assertEquals(Set.of("event/transaction/sale", "event/transaction/installment_sale",
                "event/transaction/installment_addon", "event/transaction/income", "event/payment", "event/reminder",
                "event/signature", "event/stockEvent", "event/transaction/return", "thing/customer", "thing/debt"),
                RolePermissions.SALESPERSON.keySet());
    }

    /** Whatever a viewer's own rights cover: view_owed is what a reminder needs, and it is still a no. */
    @Test
    void aViewerMayPushNothing() {
        for (String kind : RolePermissions.KINDS.keySet()) {
            String[] parts = kind.split("/");
            ObjectNode body = Fixtures.JSON.createObjectNode();
            if (parts[0].equals("thing")) {
                assertFalse(RolePermissions.mayPushThing(Role.VIEWER, parts[1], body), kind);
                assertFalse(RolePermissions.mayChangeStoredThing(Role.VIEWER, parts[1], body, null), kind);
            } else {
                if (parts.length == 3) {
                    body.put("type", parts[2]);
                }
                assertFalse(RolePermissions.mayPushEvent(Role.VIEWER, parts[1], null, body), kind);
            }
        }
        assertFalse(RolePermissions.mayPushEvent(Role.VIEWER, "transaction", null,
                Fixtures.JSON.createObjectNode().put("type", "refund")), "an unknown transaction type");
    }

    // ---- accepted

    @Test
    void aSalespersonSellsTakesPaymentsRecordsArrivedStockAndAddsCustomers() {
        List<ObjectNode> events = List.of(
                saleWithCost("null"),
                sale(p -> p.put("type", "installment_sale").put("signedAmountPesewas", 2000)),
                sale(p -> p.put("type", "installment_addon").put("signedAmountPesewas", 3300)),
                sale(p -> p.put("type", "income").put("collectionType", "debt_collection")),
                event("payment", p -> { }),
                event("reminder", p -> { }),
                event("signature", p -> { }),
                event("stockEvent", p -> p.remove("unitCostPesewas")),
                event("stockEvent", p -> p.putNull("unitCostPesewas")));
        List<ObjectNode> things = List.of(thing("customer", c -> { }), thing("debt", c -> { }));
        assertAllAccepted(pushAs(Role.SALESPERSON, events, things), 11);
    }

    // ---- rejected for a salesperson, accepted for the owner

    @Test
    void ownerOnlyFieldsAreRejected() {
        check(List.of(saleWithCost("900"), saleWithCost("0"), event("stockEvent", p -> p.put("unitCostPesewas", 900))),
                List.of(changes("product", c -> c.put("cost_price_pesewas", 900)),
                        changes("product", c -> c.putNull("cost_price_pesewas")),
                        changes("product", c -> c.put("costPricePesewas", 900)),
                        changes("shop", c -> c.put("paystackPayoutNumber", "0201234567"))));
    }

    @Test
    void priceItemShopAndSupplierChangesAreRejected() {
        check(List.of(), List.of(changes("product", c -> c.put("defaultPricePesewas", 1)),
                changes("product", c -> c.put("name", "Other")),
                changes("shop", c -> c.put("momoReceivingNumber", "0209999999")),
                thing("supplier", c -> { })));
    }

    @Test
    void moneySpentAndStockOnCreditAreRejected() {
        check(List.of(sale(p -> p.put("type", "expense")),
                sale(p -> p.put("type", "expense").put("owedAmountPesewas", 3300)
                        .put("supplierId", UUID.randomUUID().toString())),
                sale(p -> p.put("type", "supplier_payment"))), List.of());
    }

    @Test
    void stockCountsAndOtherStockChangesAreRejected() {
        check(List.of(stock(p -> p.put("kind", "count").put("countedQuantityMilli", 5000)),
                stock(p -> p.put("kind", "adjust").put("reason", "lost")),
                stock(p -> p.put("signedQuantityMilli", -5000)),
                stock(p -> p.remove("signedQuantityMilli"))), List.of());
    }

    @Test
    void debtCorrectionsAndReversalsAreRejected() {
        ObjectNode reversedStock = stock(p -> { });
        reversedStock.put("reversalOf", UUID.randomUUID().toString());
        ObjectNode reversedPayment = event("payment", p -> { });
        reversedPayment.put("reversalOf", UUID.randomUUID().toString());
        check(List.of(sale(p -> p.put("type", "income_reversal")),
                sale(p -> p.put("type", "debt_adjustment")),
                sale(p -> p.put("type", "manual_debt").put("signedAmountPesewas", 500)),
                reversedStock, reversedPayment,
                sale(p -> p.put("reversalOfTransactionId", UUID.randomUUID().toString())),
                sale(p -> p.put("reversalOfCollectionId", UUID.randomUUID().toString())),
                event("payment", p -> p.put("signedAmountPesewas", 1000)), // a payment that adds to the debt
                sale(p -> p.put("signedAmountPesewas", -1000)), // a sale that takes from it
                sale(p -> p.put("amountPesewas", -1000))),
                List.of(thing("debt", c -> c.put("deletedAt", 1796025600120L)),
                        thing("customer", c -> c.put("deletedAt", 1796025600120L))));
    }

    @Test
    void kindsThatAreNotListedAreRejected() {
        check(List.of(sale(p -> p.put("type", "refund")), sale(p -> p.remove("type")),
                event("attentionAck", p -> { })), List.of());
    }

    // ---- helpers

    /** Every record is owner_only for a salesperson, and the same records are accepted from the owner. */
    void check(List<ObjectNode> events, List<ObjectNode> things) {
        int n = events.size() + things.size();
        JsonNode asStaff = pushAs(Role.SALESPERSON, events, things);
        assertEquals(0, asStaff.get("acceptedIds").size(), asStaff.toString());
        assertEquals(Collections.nCopies(n, "owner_only"), asStaff.get("rejected").findValuesAsText("reason"));
        assertAllAccepted(pushAs(Role.OWNER, events, things), n);
    }

    static void assertAllAccepted(JsonNode res, int n) {
        assertEquals(0, res.get("rejected").size(), res.toString());
        assertEquals(n, res.get("acceptedIds").size(), res.toString());
    }

    JsonNode pushAs(Role role, List<ObjectNode> events, List<ObjectNode> things) {
        UUID user = role == Role.OWNER ? TestTokens.OWNER : staff;
        List<ObjectNode> mine = new ArrayList<>();
        for (ObjectNode e : events) {
            mine.add(e.deepCopy().put("actorId", user.toString()));
        }
        String body = given().auth().oauth2(TestTokens.token(user, role, shop)).contentType(ContentType.JSON)
                .body(Fixtures.batch(shop, device, mine, things).toString())
                .post("/v1/sync/push").then().statusCode(200).extract().asString();
        try {
            return Fixtures.JSON.readTree(body);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    ObjectNode event(String type, Consumer<ObjectNode> change) {
        ObjectNode e = Fixtures.record("events/" + type + ".json", shop);
        change.accept((ObjectNode) e.get("payload"));
        return e;
    }

    /** The sale fixture with no cost on its lines. */
    ObjectNode sale(Consumer<ObjectNode> change) {
        ObjectNode e = saleWithCost("null");
        change.accept((ObjectNode) e.get("payload"));
        return e;
    }

    ObjectNode saleWithCost(String cost) {
        return event("transaction", p -> p.put("items_json", "[{\"productId\":\"p1\",\"quantityMilli\":1000,"
                + "\"unit\":\"piece\",\"unitPricePesewas\":3300,\"total_amount\":3300,\"cost_at_sale_pesewas\":"
                + cost + "}]"));
    }

    /** Stock arrived, with no cost. */
    ObjectNode stock(Consumer<ObjectNode> change) {
        return event("stockEvent", p -> {
            p.remove("unitCostPesewas");
            change.accept(p);
        });
    }

    ObjectNode thing(String kind, Consumer<ObjectNode> change) {
        ObjectNode t = Fixtures.record("things/" + kind + ".json", shop);
        if (kind.equals("shop")) {
            t.put("id", shop.toString()); // a shop thing is keyed by the shop id
        }
        change.accept((ObjectNode) t.get("changes"));
        return t;
    }

    /** A change of only the given fields. */
    ObjectNode changes(String kind, Consumer<ObjectNode> change) {
        return thing(kind, c -> {
            c.removeAll();
            change.accept(c);
        });
    }
}
