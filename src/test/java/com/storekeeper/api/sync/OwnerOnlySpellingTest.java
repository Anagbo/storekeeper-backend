package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Audit S-17: the owner-only names are compared without case, underscores or dashes, so
 * {@code unit_cost_pesewas}, {@code UnitCostPesewas} and {@code unitCostPesewas} are one field for
 * push refusal and for pull hiding.
 */
@QuarkusTest
class OwnerOnlySpellingTest {

    static final List<String> UNIT_COST = List.of("unit_cost_pesewas", "UnitCostPesewas", "unitCostPesewas",
            "unit-cost-pesewas", "UNIT_COST_PESEWAS");
    static final List<String> COST_PRICE = List.of("cost_price_pesewas", "CostPricePesewas", "costPricePesewas",
            "cost-price-pesewas");
    static final List<String> LINE_COST = List.of("cost_at_sale_pesewas", "CostAtSalePesewas", "costAtSalePesewas");

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final String owner = TestTokens.owner(shop);
    final String salesperson = TestTokens.salesperson(shop);

    static ObjectNode obj(String json) {
        return OwnerOnlyTest.obj(json);
    }

    JsonPath push(String token, UUID actor, ObjectNode record, boolean thing) {
        record.put("actorId", actor.toString());
        ObjectNode batch = thing ? Fixtures.batch(shop, device, List.of(), List.of(record))
                : Fixtures.batch(shop, device, List.of(record), List.of());
        return given().auth().oauth2(token).contentType(ContentType.JSON).body(batch.toString())
                .post("/v1/sync/push").then().statusCode(200).extract().jsonPath();
    }

    JsonNode pull(String token) {
        return Fixtures.JSON.valueToTree(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().jsonPath().getMap(""));
    }

    @Test
    void everySpellingIsRefusedOnAThingChange() {
        for (String name : COST_PRICE) {
            assertTrue(OwnerOnly.thingWritesOwnerOnly("product", obj("{\"" + name + "\":900}")), name);
            assertTrue(OwnerOnly.thingWritesOwnerOnly("product", obj("{\"" + name + "\":null}")), name);
        }
        assertFalse(OwnerOnly.thingWritesOwnerOnly("product", obj("{\"defaultPricePesewas\":900}")));
        assertTrue(OwnerOnly.thingWritesOwnerOnly("shop", obj("{\"paystack_payout_number\":\"024\"}")));
    }

    @Test
    void aSalespersonStockArrivalWithACostInAnySpellingIsRefused() {
        for (String name : UNIT_COST) {
            ObjectNode e = Fixtures.record("events/stockEvent.json", shop);
            UUID me = UUID.randomUUID();
            ((ObjectNode) e.get("payload")).put(name, 850);
            JsonPath r = push(TestTokens.token(me, com.storekeeper.api.access.Role.SALESPERSON, shop), me, e, false);
            assertEquals(List.of("owner_only"), r.getList("rejected.reason"), name);
            assertTrue(r.getList("acceptedIds").isEmpty(), name);
        }
    }

    @Test
    void aSalespersonSaleWithACostInALineInAnySpellingIsRefused() {
        for (String name : LINE_COST) {
            ObjectNode e = Fixtures.record("events/transaction.json", shop);
            ((ObjectNode) e.get("payload")).put("items_json", "[{\"productId\":null,\"name\":\"x\",\"quantityMilli\":1000,"
                    + "\"unit\":\"piece\",\"unitPricePesewas\":100,\"total_amount\":100,\"" + name + "\":60}]");
            UUID me = UUID.randomUUID();
            JsonPath r = push(TestTokens.token(me, com.storekeeper.api.access.Role.SALESPERSON, shop), me, e, false);
            assertEquals(List.of("owner_only"), r.getList("rejected.reason"), name);
            assertTrue(r.getList("acceptedIds").isEmpty(), name);
        }
    }

    @Test
    void aSalespersonPullHidesEverySpellingOfCosts() {
        ObjectNode product = Fixtures.record("things/product.json", shop);
        ObjectNode changes = (ObjectNode) product.get("changes");
        COST_PRICE.forEach(n -> changes.put(n, 900));
        ObjectNode stock = Fixtures.record("events/stockEvent.json", shop);
        UNIT_COST.forEach(n -> ((ObjectNode) stock.get("payload")).put(n, 850));
        ObjectNode sale = Fixtures.record("events/transaction.json", shop);
        StringBuilder line = new StringBuilder("[{\"productId\":null,\"name\":\"x\",\"quantityMilli\":1000,\"unit\":\"piece\","
                + "\"unitPricePesewas\":100,\"total_amount\":100");
        LINE_COST.forEach(n -> line.append(",\"").append(n).append("\":60"));
        ((ObjectNode) sale.get("payload")).put("items_json", line.append("}]").toString());
        stock.put("actorId", TestTokens.OWNER.toString());
        sale.put("actorId", TestTokens.OWNER.toString());
        ObjectNode batch = Fixtures.batch(shop, device, List.of(stock, sale), List.of(product));
        JsonNode res = Fixtures.JSON.valueToTree(given().auth().oauth2(owner).contentType(ContentType.JSON)
                .body(batch.toString()).post("/v1/sync/push").then().statusCode(200).extract().jsonPath().getMap(""));
        assertEquals(0, res.get("rejected").size(), res.toString());

        JsonNode mine = pull(owner);
        assertEquals(Set.copyOf(COST_PRICE), Set.copyOf(fieldNames(mine.get("things").get(0).get("data"))));

        JsonNode theirs = pull(salesperson);
        for (String n : COST_PRICE) {
            assertFalse(theirs.get("things").get(0).get("data").has(n), n);
            assertFalse(theirs.get("things").get(0).get("fieldClock").has(n), n);
        }
        for (JsonNode e : theirs.get("events")) {
            String text = e.get("payload").toString().toLowerCase();
            assertFalse(text.contains("unitcost") || text.contains("unit_cost"), text);
            assertFalse(text.contains("costatsale") || text.contains("cost_at_sale"), text);
        }
        assertEquals(2, theirs.get("events").size());
    }

    static List<String> fieldNames(JsonNode n) {
        List<String> names = new java.util.ArrayList<>();
        n.fieldNames().forEachRemaining(k -> {
            if (k.toLowerCase().contains("costprice") || k.toLowerCase().contains("cost_price")
                    || k.toLowerCase().contains("cost-price")) {
                names.add(k);
            }
        });
        return names;
    }
}
