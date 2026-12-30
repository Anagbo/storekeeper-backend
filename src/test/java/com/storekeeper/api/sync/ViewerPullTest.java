package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** A viewer pulls what the owner pulls, in each of his shops, except where the Paystack money is paid out. */
@QuarkusTest
class ViewerPullTest {

    static final List<String> PAYOUT = List.of("paystackPayoutNumber", "paystackPayoutNetwork", "paystack_payout_number");

    static final List<String> COSTS = List.of("cost_price_pesewas", "cost_at_sale_pesewas", "unitCostPesewas");

    final UUID shop1 = UUID.randomUUID();
    final UUID shop2 = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final UUID viewer = UUID.randomUUID();
    final String ownerToken = TestTokens.token(owner, Role.OWNER, shop1, shop2);
    final String viewerToken = TestTokens.token(viewer, Role.VIEWER, shop1, shop2);

    @Test
    void theViewerPullsTheOwnersRecordsOfBothShopsWithoutThePayoutNumber() {
        for (UUID shop : List.of(shop1, shop2)) {
            pushEverything(shop);
            JsonNode theirs = pull(ownerToken, shop);
            JsonNode his = pull(viewerToken, shop);

            // The owner has the payout number, a cost, an expense and a supplier in this shop.
            JsonNode ownersShop = shopThing(theirs);
            for (String field : PAYOUT) {
                assertTrue(ownersShop.get("data").hasNonNull(field), "the owner sees " + field);
            }
            assertTrue(theirs.toString().contains("cost_price_pesewas"));
            assertTrue(theirs.toString().contains("cost_at_sale_pesewas"));
            assertTrue(theirs.toString().contains("unitCostPesewas"));
            assertTrue(SalespersonPullTest.transactionKinds(theirs)
                    .containsAll(Set.of("transaction/expense", "transaction/supplier_payment", "attentionAck/")));
            assertTrue(SalespersonPullTest.thingKinds(theirs).contains("supplier"));

            JsonNode hisShop = shopThing(his);
            for (String field : PAYOUT) {
                assertFalse(hisShop.get("data").has(field), "hidden from the viewer: " + field);
                assertFalse(hisShop.get("fieldClock").has(field), "no trace of it in the clock: " + field);
            }
            assertTrue(hisShop.get("data").hasNonNull("momoReceivingNumber"), "the receiving number stays");

            // And nothing else differs: the same page once the payout fields are taken out of the owner's.
            for (String part : List.of("data", "fieldClock")) {
                ((ObjectNode) ownersShop.get(part)).remove(PAYOUT);
            }
            assertEquals(theirs, his);
        }
    }

    @Test
    void anotherShopIs403() {
        UUID third = UUID.randomUUID();
        TestTokens.token(owner, Role.OWNER, third); // the same owner's, but the viewer has no row for it
        given().auth().oauth2(viewerToken).queryParam("shopId", third.toString()).get("/v1/sync/pull")
                .then().statusCode(403).body("error", equalTo("forbidden"));
        // Not with a token that lists it either: the database decides.
        String listed = TestTokens.unregistered(UUID.randomUUID(), Role.VIEWER, third);
        given().auth().oauth2(listed).queryParam("shopId", third.toString()).get("/v1/sync/pull")
                .then().statusCode(403).body("error", equalTo("forbidden"));
    }

    /** As for the owner: the plan takes away rights in the app, never records from the pull. */
    @Test
    void theFreePlanPullsTheSame() {
        pushEverything(shop1);
        JsonNode before = pull(viewerToken, shop1);
        TestPlans.put(owner, "free");
        assertEquals(before, pull(viewerToken, shop1));
    }

    /** The owner switched profit off: no cost in any spelling or clock, and everything else as before. */
    @Test
    void withTheSwitchOffTheCostsAreMissingAndNothingElse() {
        pushEverything(shop1);
        JsonNode theirs = pull(ownerToken, shop1);
        seesProfit(false);
        JsonNode his = pull(viewerToken, shop1);

        for (String cost : COSTS) {
            assertTrue(theirs.toString().contains(cost), "the owner sees " + cost);
            assertFalse(his.toString().contains(cost), "hidden: " + cost);
        }
        assertEquals(ids(theirs), ids(his), "every record still comes");
        assertTrue(SalespersonPullTest.transactionKinds(his)
                .containsAll(Set.of("transaction/expense", "transaction/supplier_payment", "attentionAck/")));
        assertTrue(SalespersonPullTest.thingKinds(his).contains("supplier"));
        assertEquals(theirs.get("cursor"), his.get("cursor"));
        assertFalse(shopThing(his).get("data").has("paystackPayoutNumber"), "the payout number stays hidden too");
        int sales = 0;
        for (JsonNode e : his.get("events")) {
            if (e.at("/payload/type").asText().equals("sale")) {
                sales++;
                assertTrue(e.at("/payload/items_json").asText().contains("\"unitPricePesewas\":1200"), e.toString());
            }
        }
        assertTrue(sales > 0, "a sale keeps its lines and prices");

        // On again: a pull from the start has them, and it is what it was at first.
        seesProfit(true);
        JsonNode again = pull(viewerToken, shop1);
        for (String cost : COSTS) {
            assertTrue(again.toString().contains(cost), "back: " + cost);
        }
    }

    /** The same token all along: the database is asked at every pull. What was hidden does not follow later. */
    @Test
    void theSwitchCountsFromTheNextPullAndIsNotCaughtUp() {
        pushEverything(shop1);
        JsonNode first = pull(viewerToken, shop1);
        assertTrue(first.toString().contains("unitCostPesewas"));

        seesProfit(false);
        pushStockArrival();
        JsonNode second = pull(viewerToken, shop1, first.get("cursor").asLong());
        assertEquals(1, second.get("events").size());
        assertFalse(second.toString().contains("unitCostPesewas"));

        seesProfit(true);
        JsonNode third = pull(viewerToken, shop1, second.get("cursor").asLong());
        assertEquals(0, third.get("events").size(), "the cursor is past it: the app must load the shop anew");
        pushStockArrival();
        JsonNode fourth = pull(viewerToken, shop1, second.get("cursor").asLong());
        assertEquals(1, fourth.get("events").size());
        assertTrue(fourth.toString().contains("unitCostPesewas"));
        JsonNode anew = pull(viewerToken, shop1, first.get("cursor").asLong());
        assertEquals(2, anew.get("events").size());
        for (JsonNode e : anew.get("events")) {
            assertTrue(e.get("payload").hasNonNull("unitCostPesewas"), "loaded anew, both have it");
        }
    }

    /** A viewer without a link is nobody's: he gets no cost. (The server makes no such viewer.) */
    @Test
    void withoutALinkThereAreNoCosts() {
        UUID shop = UUID.randomUUID();
        String stray = TestTokens.token(UUID.randomUUID(), Role.VIEWER, shop); // no owner there yet, so no link
        JsonNode r = SalespersonPullTest.push(TestTokens.token(owner, Role.OWNER, shop), Fixtures.batch(shop, device,
                List.of(Fixtures.record("events/stockEvent.json", shop).put("actorId", owner.toString())),
                List.of(Fixtures.record("things/product.json", shop))));
        assertEquals(0, r.get("rejected").size(), r.toString());
        JsonNode his = pull(stray, shop);
        assertTrue(SalespersonPullTest.thingKinds(his).contains("product"));
        for (String cost : COSTS) {
            assertFalse(his.toString().contains(cost), cost);
        }
    }

    private void seesProfit(boolean on) {
        given().auth().oauth2(ownerToken).contentType("application/json").body("{\"seesProfit\":" + on + "}")
                .post("/v1/viewers/" + viewer + "/sees-profit").then().statusCode(204);
    }

    private void pushStockArrival() {
        ObjectNode arrival = Fixtures.record("events/stockEvent.json", shop1).put("actorId", owner.toString());
        JsonNode r = SalespersonPullTest.push(ownerToken, Fixtures.batch(shop1, device, List.of(arrival), List.of()));
        assertEquals(0, r.get("rejected").size(), r.toString());
    }

    private static List<String> ids(JsonNode page) {
        return Stream.of("events", "things").flatMap(k -> page.get(k).findValuesAsText("seq").stream()).toList();
    }

    /** One of every event type and thing kind of the fixtures, and an expense and a supplier payment. */
    private void pushEverything(UUID shop) {
        List<ObjectNode> events = Stream.concat(
                Fixtures.EVENTS.stream().map(type -> Fixtures.record("events/" + type + ".json", shop)),
                Stream.of("expense", "supplier_payment").map(kind -> {
                    ObjectNode e = Fixtures.record("events/transaction.json", shop);
                    ((ObjectNode) e.get("payload")).put("type", kind).put("items_json", "[]");
                    return e;
                })).map(e -> e.put("actorId", owner.toString())).toList();
        List<ObjectNode> things = Fixtures.THINGS.stream()
                .map(kind -> Fixtures.record("things/" + kind + ".json", shop)).toList();
        for (ObjectNode t : things) {
            if (t.get("kind").asText().equals("shop")) {
                t.put("id", shop.toString());
                ((ObjectNode) t.get("changes")).put("momoReceivingNumber", "0241234567")
                        .put("paystackPayoutNumber", "0201234567").put("paystackPayoutNetwork", "MTN")
                        .put("paystack_payout_number", "0201234567");
            }
        }
        JsonNode r = SalespersonPullTest.push(ownerToken, Fixtures.batch(shop, device, events, things));
        assertEquals(0, r.get("rejected").size(), r.toString());
    }

    private static JsonNode shopThing(JsonNode page) {
        for (JsonNode t : page.get("things")) {
            if (t.get("kind").asText().equals("shop")) {
                return t;
            }
        }
        throw new AssertionError("no shop record in " + page);
    }

    private static JsonNode pull(String token, UUID shop) {
        return pull(token, shop, 0);
    }

    private static JsonNode pull(String token, UUID shop, long since) {
        return SalespersonPullTest.json(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", since).get("/v1/sync/pull").then().statusCode(200).extract().asString());
    }
}
