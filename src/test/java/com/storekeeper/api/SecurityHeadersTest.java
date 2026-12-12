package com.storekeeper.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;

/** Audit S-21: nosniff on every answer; no-store on the auth and sync answers, errors included. */
@QuarkusTest
class SecurityHeadersTest {

    final String ip = "10.7." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(1, 255);

    Response login() {
        return given().header("X-Forwarded-For", ip).contentType(ContentType.JSON)
                .body(Map.of("phone", "+233240000000", "pin", "482913", "deviceId", UUID.randomUUID().toString(),
                        "deviceName", "phone"))
                .post("/v1/auth/login");
    }

    @Test
    void authAnswersAreNotStoredAndNotSniffed() {
        Response r = login(); // a 401: the refusal carries the headers too
        r.then().statusCode(401).header("Cache-Control", equalTo("no-store"))
                .header("X-Content-Type-Options", equalTo("nosniff"));
        given().header("X-Forwarded-For", ip).contentType(ContentType.JSON).body("{}")
                .post("/v1/auth/refresh").then().header("Cache-Control", equalTo("no-store"))
                .header("X-Content-Type-Options", equalTo("nosniff"));
    }

    @Test
    void syncAnswersAreNotStoredAndNotSniffed() {
        UUID shop = UUID.randomUUID();
        given().auth().oauth2(TestTokens.owner(shop)).queryParam("shopId", shop.toString()).get("/v1/sync/pull")
                .then().statusCode(200).header("Cache-Control", equalTo("no-store"))
                .header("X-Content-Type-Options", equalTo("nosniff"));
        given().get("/v1/sync/pull").then().statusCode(401).header("Cache-Control", equalTo("no-store"))
                .header("X-Content-Type-Options", equalTo("nosniff"));
        given().auth().oauth2(TestTokens.owner(shop)).contentType(ContentType.JSON).body("not json")
                .post("/v1/sync/push").then().header("Cache-Control", equalTo("no-store"))
                .header("X-Content-Type-Options", equalTo("nosniff"));
    }

    @Test
    void versionStaysCacheableButIsNotSniffed() {
        Response r = given().get("/v1/version");
        r.then().statusCode(200).header("X-Content-Type-Options", equalTo("nosniff"))
                .header("Cache-Control", not(equalTo("no-store")));
    }

    @Test
    void anUnknownPathIsNotSniffedEither() {
        given().get("/nothing-here").then().statusCode(404).header("X-Content-Type-Options", equalTo("nosniff"));
    }

    @Test
    void onlyTheTwoPrefixesAreNoStore() {
        assertTrue(SecurityHeaders.noStore("/v1/auth/login"));
        assertTrue(SecurityHeaders.noStore("/v1/sync/push"));
        assertFalse(SecurityHeaders.noStore("/v1/version"));
        assertFalse(SecurityHeaders.noStore("/v1/authx"));
        assertFalse(SecurityHeaders.noStore("/healthz/live"));
        assertFalse(SecurityHeaders.noStore(null));
    }
}
