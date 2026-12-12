package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Audit S-9: a {@code shop} thing is keyed by its own shop's id, so shop B cannot take shop A's record. */
@QuarkusTest
class ShopThingIdTest {

    final UUID a = UUID.randomUUID();
    final UUID b = UUID.randomUUID();
    final UUID device = UUID.randomUUID();

    ObjectNode shopThing(UUID shop, UUID id, String name) {
        ObjectNode t = Fixtures.record("things/shop.json", shop);
        t.put("id", id.toString());
        ((ObjectNode) t.get("changes")).put("name", name);
        return t;
    }

    JsonNode push(String token, ObjectNode batch) {
        return Fixtures.JSON.valueToTree(given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(batch.toString()).post("/v1/sync/push").then().statusCode(200).extract().jsonPath().getMap(""));
    }

    JsonNode pull(String token, UUID shop) {
        return Fixtures.JSON.valueToTree(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().jsonPath().getMap(""));
    }

    @Test
    void anotherShopCannotStoreAShopThingUnderTheFirstShopsId() {
        String tokenA = TestTokens.owner(a);
        String tokenB = TestTokens.owner(b);
        assertEquals(List.of(a.toString()), ids(push(tokenA,
                Fixtures.batch(a, device, List.of(), List.of(shopThing(a, a, "Shop A")))).get("acceptedIds")));

        JsonNode res = push(tokenB, Fixtures.batch(b, device, List.of(), List.of(shopThing(b, a, "Taken over"))));
        assertEquals(0, res.get("acceptedIds").size(), res.toString());
        assertEquals("invalid", res.get("rejected").get(0).get("reason").asText());

        // Shop A's record is as it was, and shop B has none.
        JsonNode theirs = pull(tokenA, a).get("things").get(0);
        assertEquals("Shop A", theirs.get("data").get("name").asText());
        assertEquals(0, pull(tokenB, b).get("things").size());
    }

    @Test
    void aShopThingWithAnyOtherIdIsInvalidForTheOwnShopToo() {
        String token = TestTokens.owner(b);
        JsonNode res = push(token, Fixtures.batch(b, device, List.of(), List.of(shopThing(b, UUID.randomUUID(), "x"))));
        assertEquals("invalid", res.get("rejected").get(0).get("reason").asText());
    }

    @Test
    void theShopsOwnRecordWorksAlsoInARestorePush() {
        String token = TestTokens.owner(a);
        ObjectNode batch = Fixtures.batch(a, device, List.of(), List.of(shopThing(a, a, "Own")));
        batch.put("restore", true);
        JsonNode res = push(token, batch);
        assertEquals(List.of(a.toString()), ids(res.get("acceptedIds")), res.toString());
        assertTrue(res.get("rejected").isEmpty());
        assertEquals("Own", pull(token, a).get("things").get(0).get("data").get("name").asText());
    }

    static List<String> ids(JsonNode array) {
        return array.findValuesAsText("id").isEmpty()
                ? Fixtures.JSON.convertValue(array, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { })
                : array.findValuesAsText("id");
    }
}
