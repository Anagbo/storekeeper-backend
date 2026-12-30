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
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** GET /v1/shops/{shopId}/changes: what was changed, for the owner and the viewers of the shop. */
@QuarkusTest
class ShopChangesTest {

    static final long T = 1796022000000L;

    @Inject
    AgroalDataSource database;

    final UUID shop = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final UUID viewer = UUID.randomUUID();
    final UUID item = UUID.randomUUID();
    final UUID customer = UUID.randomUUID();
    String ownerToken;
    String viewerToken;

    @BeforeEach
    void aShopWithAViewer() throws SQLException {
        ownerToken = TestTokens.token(owner, Role.OWNER, shop);
        viewerToken = TestTokens.token(viewer, Role.VIEWER, shop);
        run("UPDATE app_user SET name = 'Ama Mensah' WHERE id = '" + owner + "'");
        push(thing("product", item, T, "{\"name\":\"Milo 400g\",\"defaultPricePesewas\":1200}"),
                thing("customer", customer, T, "{\"name\":\"Kojo\",\"phone\":\"0241234567\"}"));
    }

    @Test
    void theOwnerAndTheViewerReadEveryChange() {
        UUID level = UUID.randomUUID();
        push(thing("priceLevel", level, T, "{\"name\":\"Wholesale\"}"));
        push(thing("product", item, T + 1, "{\"defaultPricePesewas\":1300,\"cost_price_pesewas\":900}"));
        push(thing("itemPrice", UUID.randomUUID(), T + 2, "{\"productId\":\"" + item + "\",\"priceLevelId\":\"" + level
                + "\",\"pricePesewas\":1000}"));
        push(thing("customer", customer, T + 3, "{\"deletedAt\":" + (T + 3) + "}"));
        push(thing("customer", customer, T + 4, "{\"deletedAt\":null}"));

        JsonNode page = page(viewerToken, 0, 500);
        assertEquals(page(ownerToken, 0, 500), page);
        assertEquals(List.of("price item Milo 400g null 1200>1300", "cost item Milo 400g null null>900",
                "level_price item Milo 400g Wholesale null>1000", "deleted customer Kojo null null>null",
                "restored customer Kojo null null>null"), lines(page));
        JsonNode first = page.at("/changes/0");
        assertEquals(Set.of("n", "kind", "thing", "thingId", "name", "levelName", "old", "new", "byId", "byName", "at",
                "receivedAt"), new HashSet<>(names(first)));
        assertEquals(item.toString(), first.get("thingId").asText());
        assertEquals(item.toString(), page.at("/changes/2/thingId").asText(), "the item, not the price record");
        assertEquals(customer.toString(), page.at("/changes/3/thingId").asText());
        assertEquals(owner.toString(), first.get("byId").asText());
        assertEquals("Ama Mensah", first.get("byName").asText());
        assertEquals(T + 1, first.get("at").asLong());
        assertTrue(first.get("receivedAt").asLong() > T);
        assertEquals(page.at("/changes/4/n"), page.get("next"));
        assertFalse(page.get("hasMore").asBoolean());
        assertFalse(page.toString().contains("0241234567"), "no phone number of a customer");
    }

    /** The same token all along: the switch is read from the database at every call. */
    @Test
    void withTheSwitchOffTheViewerGetsNoCostRow() {
        push(thing("product", item, T + 1, "{\"defaultPricePesewas\":1300,\"cost_price_pesewas\":900}"));
        push(thing("product", item, T + 2, "{\"cost_price_pesewas\":950}"));
        assertEquals(3, page(viewerToken, 0, 500).get("changes").size());

        seesProfit(false);
        JsonNode his = page(viewerToken, 0, 500);
        assertEquals(List.of("price item Milo 400g null 1200>1300"), lines(his));
        JsonNode theirs = page(ownerToken, 0, 500);
        assertEquals(3, theirs.get("changes").size(), "the owner has no switch");
        assertEquals(theirs.get("next"), his.get("next"), "past the hidden rows");

        seesProfit(true);
        assertEquals(theirs, page(viewerToken, 0, 500));
    }

    @Test
    void pagingOverHiddenCostRowsReachesTheEnd() {
        for (int i = 1; i <= 5; i++) {
            push(thing("product", item, T + i, "{\"cost_price_pesewas\":" + (900 + i) + "}"));
        }
        push(thing("product", item, T + 6, "{\"defaultPricePesewas\":1300}"));
        push(thing("product", item, T + 7, "{\"cost_price_pesewas\":null}"));
        seesProfit(false);
        for (int limit = 1; limit <= 7; limit++) {
            List<String> seen = new ArrayList<>();
            long after = 0;
            int calls = 0;
            JsonNode page;
            do {
                page = page(viewerToken, after, limit);
                assertTrue(page.get("next").asLong() > after, "it moves on, also when all are hidden");
                after = page.get("next").asLong();
                seen.addAll(lines(page));
                calls++;
            } while (page.get("hasMore").asBoolean());
            assertEquals((7 + limit - 1) / limit, calls);
            assertEquals(List.of("price item Milo 400g null 1200>1300"), seen, "limit " + limit);
            JsonNode end = page(viewerToken, after, limit);
            assertEquals(0, end.get("changes").size());
            assertEquals(after, end.get("next").asLong(), "at the end it stays where it is");
        }
        assertEquals(7, page(ownerToken, 0, 500).get("changes").size());
    }

    @Test
    void aSalespersonAnotherOwnerAndNoTokenAreRefused() throws SQLException {
        push(thing("product", item, T + 1, "{\"defaultPricePesewas\":1300}"));
        UUID otherShop = UUID.randomUUID();
        String stranger = TestTokens.token(UUID.randomUUID(), Role.OWNER, otherShop);
        read(TestTokens.token(UUID.randomUUID(), Role.SALESPERSON, shop), shop, 0, 500).statusCode(403)
                .body("error", equalTo("forbidden"));
        read(stranger, shop, 0, 500).statusCode(403).body("error", equalTo("forbidden"));
        // Not with a token that lists the shop either: the database decides.
        read(TestTokens.unregistered(UUID.randomUUID(), Role.OWNER, shop), shop, 0, 500).statusCode(403);
        read(viewerToken, otherShop, 0, 500).statusCode(403).body("error", equalTo("forbidden"));
        given().get("/v1/shops/" + shop + "/changes").then().statusCode(401);
        read(stranger, otherShop, 0, 500).statusCode(200).body("changes.size()", equalTo(0))
                .body("next", equalTo(0));

        run("DELETE FROM membership WHERE user_id = '" + viewer + "'");
        read(viewerToken, shop, 0, 500).statusCode(403);
    }

    @Test
    void theFreePlanDoesNotHaveIt() {
        push(thing("product", item, T + 1, "{\"defaultPricePesewas\":1300}"));
        TestPlans.put(owner, "free");
        for (String token : List.of(ownerToken, viewerToken)) {
            read(token, shop, 0, 500).statusCode(403).body("error", equalTo("not_in_plan"));
        }
        // It is kept all the same, and there when the plan is.
        push(thing("product", item, T + 2, "{\"defaultPricePesewas\":1400}"));
        TestPlans.put(owner, "pilot");
        assertEquals(List.of("price item Milo 400g null 1200>1300", "price item Milo 400g null 1300>1400"),
                lines(page(viewerToken, 0, 500)));
    }

    @Test
    void badNumbersAndIdsAre400() {
        read(ownerToken, shop, -1, 500).statusCode(400);
        read(ownerToken, shop, 0, 0).statusCode(400);
        given().auth().oauth2(ownerToken).get("/v1/shops/nothing/changes").then().statusCode(400)
                .body("error", equalTo("invalid_shopId"));
        page(ownerToken, 0, 100000); // cut to 500
    }

    private void seesProfit(boolean on) {
        given().auth().oauth2(ownerToken).contentType("application/json").body(Map.of("seesProfit", on))
                .post("/v1/viewers/" + viewer + "/sees-profit").then().statusCode(204);
    }

    private ObjectNode thing(String kind, UUID id, long at, String changes) {
        ObjectNode t = Fixtures.JSON.createObjectNode();
        t.put("id", id.toString()).put("shopId", shop.toString()).put("kind", kind)
                .put("deviceId", "0193a8c0-0000-7000-8000-0000000000d1").put("actorId", owner.toString()).put("at", at)
                .set("changes", SalespersonPullTest.json(changes));
        return t;
    }

    private void push(ObjectNode... things) {
        JsonNode r = SalespersonPullTest.push(ownerToken,
                Fixtures.batch(shop, UUID.randomUUID(), List.of(), List.of(things)));
        assertEquals(0, r.get("rejected").size(), r.toString());
    }

    private static ValidatableResponse read(String token, UUID shop, long after, int limit) {
        return given().auth().oauth2(token).queryParam("after", after).queryParam("limit", limit)
                .get("/v1/shops/" + shop + "/changes").then();
    }

    private JsonNode page(String token, long after, int limit) {
        return SalespersonPullTest.json(read(token, shop, after, limit).statusCode(200).extract().asString());
    }

    private static List<String> lines(JsonNode page) {
        List<String> out = new ArrayList<>();
        for (JsonNode c : page.get("changes")) {
            out.add(String.join(" ", c.get("kind").asText(), c.get("thing").asText(), c.get("name").asText(),
                    c.get("levelName").asText(), c.get("old").asText() + ">" + c.get("new").asText()));
        }
        return out;
    }

    private static List<String> names(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.fieldNames().forEachRemaining(out::add);
        return out;
    }

    private void run(String sql) throws SQLException {
        try (Connection c = database.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
