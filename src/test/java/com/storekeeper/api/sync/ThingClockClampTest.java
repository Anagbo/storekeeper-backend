package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Audit S-8: a thing change's time is stored at most 2 minutes ahead of the server, so a fast clock cannot win for good. */
@QuarkusTest
class ThingClockClampTest {

    static final UUID SHOP = UUID.randomUUID();
    static final Caller OWNER = new Caller(TestTokens.OWNER, Role.OWNER, Set.of(SHOP), UUID.randomUUID());
    static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");

    static ObjectNode change(UUID id, long at, String name) {
        ObjectNode t = Fixtures.load("things/customer.json");
        t.put("id", id.toString());
        t.put("shopId", SHOP.toString());
        t.put("at", at);
        t.put("deviceId", UUID.randomUUID().toString());
        ((ObjectNode) t.get("changes")).put("name", name).remove("createdAt");
        return t;
    }

    static long storedAt(ObjectNode record, Instant now) {
        PushRecords.Checked<PushRecords.Thing> c = PushRecords.thing(record, SHOP, OWNER, now);
        assertEquals(null, c.reason());
        return c.record().at();
    }

    @Test
    void aTimeJustWithinTwoMinutesIsKept() {
        long at = NOW.plus(Duration.ofSeconds(100)).toEpochMilli();
        assertEquals(at, storedAt(change(UUID.randomUUID(), at, "A"), NOW));
        long exactly = NOW.plus(Duration.ofMinutes(2)).toEpochMilli();
        assertEquals(exactly, storedAt(change(UUID.randomUUID(), exactly, "A"), NOW));
        long past = NOW.minus(Duration.ofDays(3)).toEpochMilli();
        assertEquals(past, storedAt(change(UUID.randomUUID(), past, "A"), NOW));
    }

    @Test
    void aTimeTwentyThreeHoursAheadIsStoredTwoMinutesAhead() {
        long at = NOW.plus(Duration.ofHours(23)).toEpochMilli();
        assertEquals(NOW.plus(Duration.ofMinutes(2)).toEpochMilli(), storedAt(change(UUID.randomUUID(), at, "A"), NOW));
    }

    @Test
    void aLaterRealEditWinsOverAFastClock() {
        UUID id = UUID.randomUUID();
        ObjectNode fast = change(id, NOW.plus(Duration.ofHours(23)).toEpochMilli(), "Fast clock");
        Instant later = NOW.plus(Duration.ofMinutes(10));
        ObjectNode real = change(id, later.toEpochMilli(), "Real edit");
        ThingMerge.State state = ThingMerge.merge(ThingMerge.State.empty(),
                (ObjectNode) fast.get("changes"), storedAt(fast, NOW), fast.get("deviceId").asText());
        state = ThingMerge.merge(state, (ObjectNode) real.get("changes"), storedAt(real, later),
                real.get("deviceId").asText());
        assertEquals("Real edit", state.fields().get("name").asText());
    }

    @Test
    void pushedAheadItComesBackClampedOnPull() {
        UUID shop = UUID.randomUUID();
        String token = TestTokens.owner(shop);
        UUID id = UUID.randomUUID();
        long before = System.currentTimeMillis();
        ObjectNode t = Fixtures.record("things/customer.json", shop);
        t.put("id", id.toString());
        t.put("at", before + Duration.ofHours(23).toMillis());
        ObjectNode batch = Fixtures.batch(shop, UUID.randomUUID(), List.of(), List.of(t));
        JsonNode res = Fixtures.JSON.valueToTree(given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(batch.toString()).post("/v1/sync/push").then().statusCode(200).extract().jsonPath().getMap(""));
        assertEquals(0, res.get("rejected").size(), res.toString());
        JsonNode pulled = Fixtures.JSON.valueToTree(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().jsonPath().getMap(""));
        long stamp = 0;
        for (JsonNode field : pulled.get("things").get(0).get("fieldClock")) {
            stamp = Math.max(stamp, field.get("t").asLong());
        }
        long limit = System.currentTimeMillis() + Duration.ofMinutes(2).toMillis();
        assertTrue(stamp <= limit, "stored " + stamp + " above " + limit);
        assertTrue(stamp >= before + Duration.ofMinutes(2).toMillis() - 1000, "stored " + stamp);
    }
}
