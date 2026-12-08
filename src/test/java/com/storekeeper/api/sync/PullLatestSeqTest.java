package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** {@code latestSeq} on the pull answer: the shop's highest stored seq, whatever the page holds. */
@QuarkusTest
class PullLatestSeqTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final String token = TestTokens.owner(shop);

    String event(int amount) {
        return """
                {"id":"%s","shopId":"%s","deviceId":"%s","actorId":"%s","type":"payment","v":1,
                 "createdAt":1796025600000,"payload":{"amountPesewas":%d}}"""
                .formatted(UUID.randomUUID(), shop, device, TestTokens.OWNER, amount);
    }

    String product() {
        return """
                {"id":"%s","shopId":"%s","deviceId":"%s","kind":"product","at":1796025600000,
                 "changes":{"name":"Milo","defaultPricePesewas":1200}}""".formatted(UUID.randomUUID(), shop, device);
    }

    /** Pushes and returns the shop's latest seq as the push reply gives it. */
    long push(String events, String things) {
        return given().auth().oauth2(token).contentType(ContentType.JSON)
                .body("""
                        {"deviceId":"%s","batchId":"%s","shopId":"%s","events":[%s],"things":[%s]}"""
                        .formatted(device, UUID.randomUUID(), shop, events, things))
                .post("/v1/sync/push").then().statusCode(200).extract().jsonPath().getLong("cursor");
    }

    JsonPath pull(long since, int limit) {
        return given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", since).queryParam("limit", limit)
                .get("/v1/sync/pull").then().statusCode(200).extract().jsonPath();
    }

    @Test
    void latestSeqIsTheHighestSeqAlsoForAStaleCursorAndAnEmptyPage() {
        push(event(1), "");
        long highest = push("", product()); // the highest seq is a thing's, not an event's

        JsonPath all = pull(0, 500);
        assertEquals(highest, all.getLong("latestSeq"));
        assertEquals(highest, all.getLong("cursor"));

        for (long since : new long[] {highest, highest + 5000}) {
            JsonPath empty = pull(since, 500);
            assertTrue(empty.getList("events").isEmpty());
            assertTrue(empty.getList("things").isEmpty());
            assertEquals(since, empty.getLong("cursor"));
            assertEquals(highest, empty.getLong("latestSeq"));
        }
    }

    @Test
    void latestSeqIsZeroForAShopWithNoRecords() {
        JsonPath fresh = pull(0, 500);
        assertEquals(0, fresh.getLong("latestSeq"));

        JsonPath stale = pull(5000, 500);
        assertEquals(0, stale.getLong("latestSeq"));
        assertEquals(5000, stale.getLong("cursor"));
    }

    /** contract/batches/pull-latest-seq.json; only the stale case's latestSeq depends on the database. */
    @Test
    void pullAnswersMatchTheContractFixture() throws Exception {
        ObjectNode fixture = Fixtures.load("batches/pull-latest-seq.json");
        assertEquals(fixture.at("/emptyShop/response"), answer(fixture.at("/emptyShop/since").asLong()));

        long highest = push(event(1) + "," + event(2), "");
        ObjectNode stale = (ObjectNode) fixture.at("/stale/response");
        stale.put("latestSeq", Math.toIntExact(highest)); // an int node, as the parsed answer has
        assertEquals(stale, answer(fixture.at("/stale/since").asLong()));
    }

    /** The whole pull answer as JSON. */
    JsonNode answer(long since) throws Exception {
        return new ObjectMapper().readTree(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", since).get("/v1/sync/pull").then().statusCode(200).extract().asString());
    }

    @Test
    void latestSeqOfAMiddlePageIsTheShopsHighestNotThePages() {
        long highest = push(event(1) + "," + event(2) + "," + event(3) + "," + event(4), "");

        JsonPath first = pull(0, 1);
        JsonPath middle = pull(first.getLong("cursor"), 2);
        assertTrue(middle.getBoolean("hasMore"));
        assertTrue(middle.getLong("cursor") < highest);
        assertEquals(highest, first.getLong("latestSeq"));
        assertEquals(highest, middle.getLong("latestSeq"));
    }
}
