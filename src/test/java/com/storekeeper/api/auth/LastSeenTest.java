package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A device's last seen time moves on push and pull, at most once every 5 minutes. */
@QuarkusTest
class LastSeenTest {

    final AuthClient client = new AuthClient();
    MovableClock clock;

    @BeforeEach
    void freeze() {
        clock = MovableClock.install();
    }

    static long lastSeen(AuthClient.Owner o) {
        return given().auth().oauth2(o.access()).get("/v1/devices").then().statusCode(200)
                .extract().jsonPath().getLong("find { it.id == '%s' }.lastSeenAt".formatted(o.deviceId));
    }

    static void pull(AuthClient.Owner o, UUID shop, int status) {
        given().auth().oauth2(o.access()).queryParam("shopId", shop.toString()).get("/v1/sync/pull")
                .then().statusCode(status);
    }

    static void push(AuthClient.Owner o) {
        UUID user = UUID.fromString((String) o.session.get("userId"));
        given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(AuthFlowTest.pushOne(o.shopId, o.deviceId, user)).post("/v1/sync/push").then().statusCode(200);
    }

    @Test
    void pullAndPushMoveItAtMostEveryFiveMinutes() {
        AuthClient.Owner o = client.newOwner();
        long start = clock.now().toEpochMilli();
        assertEquals(start, lastSeen(o));

        clock.advance(Duration.ofMinutes(4));
        pull(o, o.shopId, 200);
        push(o);
        assertEquals(start, lastSeen(o), "too soon");

        clock.advance(Duration.ofMinutes(1));
        pull(o, o.shopId, 200);
        assertEquals(clock.now().toEpochMilli(), lastSeen(o), "moved by a pull");

        long second = lastSeen(o);
        clock.advance(Duration.ofMinutes(4));
        push(o);
        assertEquals(second, lastSeen(o), "too soon");
        clock.advance(Duration.ofMinutes(1));
        push(o);
        assertEquals(clock.now().toEpochMilli(), lastSeen(o), "moved by a push");
    }

    @Test
    void aRefusedPullDoesNotMoveIt() {
        AuthClient.Owner o = client.newOwner();
        long start = lastSeen(o);
        clock.advance(Duration.ofMinutes(10));
        pull(o, UUID.randomUUID(), 403);
        assertEquals(start, lastSeen(o));
    }
}
