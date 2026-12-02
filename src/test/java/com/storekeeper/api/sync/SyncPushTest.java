package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;

import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Push basics; the full contract scenarios live in SyncContractTest. */
@QuarkusTest
class SyncPushTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();

    String batch(String events, String things) {
        return """
                {"deviceId":"%s","batchId":"%s","shopId":"%s","events":[%s],"things":[%s]}"""
                .formatted(device, UUID.randomUUID(), shop, events, things);
    }

    String event(UUID id, String type, String money) {
        return """
                {"id":"%s","shopId":"%s","deviceId":"%s","actorId":"%s","type":"%s","v":1,
                 "createdAt":1796025600000,"payload":{"amountPesewas":%s}}"""
                .formatted(id, shop, device, TestTokens.OWNER, type, money);
    }

    @Test
    void acceptsAnEventAndAThing() {
        UUID e = UUID.randomUUID();
        UUID t = UUID.randomUUID();
        String thing = """
                {"id":"%s","shopId":"%s","deviceId":"%s","kind":"product","at":1796025600000,
                 "changes":{"name":"Milo","defaultPricePesewas":1200}}""".formatted(t, shop, device);
        given().auth().oauth2(TestTokens.owner(shop)).contentType(ContentType.JSON)
                .body(batch(event(e, "payment", "500"), thing))
                .post("/v1/sync/push")
                .then().statusCode(200)
                .body("acceptedIds", contains(e.toString(), t.toString()))
                .body("rejected", empty())
                .body("cursor", greaterThan(0));
    }

    @Test
    void rejectsUnknownTypeAndDecimalMoneyPerRecord() {
        UUID bad1 = UUID.randomUUID();
        UUID bad2 = UUID.randomUUID();
        given().auth().oauth2(TestTokens.owner(shop)).contentType(ContentType.JSON)
                .body(batch(event(bad1, "sale", "500") + "," + event(bad2, "payment", "5.5"), ""))
                .post("/v1/sync/push")
                .then().statusCode(200)
                .body("acceptedIds", empty())
                .body("rejected.reason", contains("unknown_type", "non_integer_money"));
    }

    @Test
    void batchShopNotInTokenIs403() {
        given().auth().oauth2(TestTokens.owner(UUID.randomUUID())).contentType(ContentType.JSON)
                .body(batch("", ""))
                .post("/v1/sync/push")
                .then().statusCode(403);
    }

    @Test
    void pushForAnUnregisteredShopIsRejectedAndCreatesNothing() {
        UUID e = UUID.randomUUID();
        String token = TestTokens.unregistered(UUID.randomUUID(), Role.OWNER, shop);
        given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(batch(event(e, "payment", "500"), ""))
                .post("/v1/sync/push")
                .then().statusCode(404)
                .body("error", equalTo("shop_not_registered"));
        given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull")
                .then().statusCode(200)
                .body("events", empty());
    }

    @Test
    void missingShopIdIs400() {
        given().auth().oauth2(TestTokens.owner(shop)).contentType(ContentType.JSON)
                .body("{\"deviceId\":\"" + device + "\"}")
                .post("/v1/sync/push")
                .then().statusCode(400);
    }

    @Test
    void pullPagesInSeqOrderWithHasMore() {
        String token = TestTokens.owner(shop);
        UUID e1 = UUID.randomUUID();
        UUID e2 = UUID.randomUUID();
        UUID e3 = UUID.randomUUID();
        given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(batch(event(e1, "payment", "1") + "," + event(e2, "payment", "2") + ","
                        + event(e3, "payment", "3"), ""))
                .post("/v1/sync/push").then().statusCode(200);
        int cursor = given().auth().oauth2(token).queryParam("shopId", shop.toString()).queryParam("limit", 2)
                .get("/v1/sync/pull")
                .then().statusCode(200)
                .body("events.id", contains(e1.toString(), e2.toString()))
                .body("hasMore", equalTo(true))
                .extract().path("cursor");
        given().auth().oauth2(token).queryParam("shopId", shop.toString()).queryParam("since", cursor)
                .get("/v1/sync/pull")
                .then().statusCode(200)
                .body("events.id", contains(e3.toString()))
                .body("hasMore", equalTo(false));
    }

    @Test
    void pullForAShopNotInTokenIs403() {
        given().auth().oauth2(TestTokens.owner(shop)).queryParam("shopId", UUID.randomUUID().toString())
                .get("/v1/sync/pull").then().statusCode(403);
    }

    @Test
    void repeatedEventIsAcceptedAgainWithoutChange() {
        UUID e = UUID.randomUUID();
        String body = batch(event(e, "payment", "700"), "");
        String token = TestTokens.owner(shop);
        int first = given().auth().oauth2(token).contentType(ContentType.JSON).body(body)
                .post("/v1/sync/push").then().statusCode(200).extract().path("cursor");
        given().auth().oauth2(token).contentType(ContentType.JSON).body(body)
                .post("/v1/sync/push")
                .then().statusCode(200)
                .body("acceptedIds", contains(e.toString()))
                .body("cursor", equalTo(first));
    }
}
