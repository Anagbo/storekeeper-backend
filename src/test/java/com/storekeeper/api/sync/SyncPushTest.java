package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;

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
                 "createdAt":"2026-11-30T08:00:00Z","payload":{"amountPesewas":%s}}"""
                .formatted(id, shop, device, device, type, money);
    }

    @Test
    void acceptsAnEventAndAThing() {
        UUID e = UUID.randomUUID();
        UUID t = UUID.randomUUID();
        String thing = """
                {"id":"%s","shopId":"%s","deviceId":"%s","kind":"product","at":"2026-11-30T08:00:00Z",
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
    void missingShopIdIs400() {
        given().auth().oauth2(TestTokens.owner(shop)).contentType(ContentType.JSON)
                .body("{\"deviceId\":\"" + device + "\"}")
                .post("/v1/sync/push")
                .then().statusCode(400);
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
