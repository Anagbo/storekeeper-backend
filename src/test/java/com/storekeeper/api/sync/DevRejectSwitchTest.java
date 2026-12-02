package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Switch storekeeper.dev.reject-pushed-records on: the push comes back rejected and nothing is stored. */
@QuarkusTest
@TestProfile(DevRejectSwitchTest.On.class)
class DevRejectSwitchTest {

    public static class On implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("storekeeper.dev.reject-pushed-records", "true");
        }
    }

    @Test
    void switchOnRejectsTheRecordAndStoresNothing() {
        UUID shop = UUID.randomUUID();
        UUID e = UUID.randomUUID();
        push(shop, e).then().statusCode(200)
                .body("acceptedIds", empty())
                .body("rejected.id", contains(e.toString()))
                .body("rejected.reason", contains("dev_forced_rejection"));
        given().auth().oauth2(TestTokens.owner(shop)).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).body("events", empty());
    }

    /** Also used by the switch-off test: the same push, a payment event. */
    static Response push(UUID shop, UUID id) {
        UUID device = UUID.randomUUID();
        String body = """
                {"deviceId":"%s","batchId":"%s","shopId":"%s","things":[],"events":[
                 {"id":"%s","shopId":"%s","deviceId":"%s","actorId":"%s","type":"payment","v":1,
                  "createdAt":1796025600000,"payload":{"amountPesewas":500}}]}"""
                .formatted(device, UUID.randomUUID(), shop, id, shop, device, TestTokens.OWNER);
        return given().auth().oauth2(TestTokens.owner(shop)).contentType(ContentType.JSON)
                .body(body).post("/v1/sync/push");
    }
}
