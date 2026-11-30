package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Rotation, reuse detection, sliding and absolute lifetimes (design section 13). */
@QuarkusTest
class RefreshTokenTest {

    final AuthClient client = new AuthClient();
    MovableClock clock;

    @BeforeEach
    void clock() {
        clock = MovableClock.install();
    }

    String refreshOk(String token) {
        return client.refresh(token).statusCode(200).extract().path("refreshToken");
    }

    @Test
    void everyRefreshRotatesTheToken() {
        AuthClient.Owner o = client.newOwner();
        String r2 = refreshOk(o.refresh());
        assertNotEquals(o.refresh(), r2);
        String r3 = refreshOk(r2);
        assertNotEquals(r2, r3);
        refreshOk(r3);
    }

    @Test
    void reusingARotatedTokenRevokesTheWholeFamily() {
        AuthClient.Owner o = client.newOwner();
        String r2 = refreshOk(o.refresh());
        client.refresh(o.refresh()).statusCode(401).body("error", equalTo("invalid_refresh"));
        client.refresh(r2).statusCode(401);
    }

    @Test
    void anotherSignInIsAnotherFamily() {
        AuthClient.Owner o = client.newOwner();
        String other = client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200)
                .extract().path("refreshToken");
        refreshOk(o.refresh());
        client.refresh(o.refresh()).statusCode(401); // revokes the first family only
        refreshOk(other);
    }

    @Test
    void logoutEndsTheFamily() {
        AuthClient.Owner o = client.newOwner();
        String r2 = refreshOk(o.refresh());
        client.logout(r2).statusCode(204);
        client.refresh(r2).statusCode(401);
        client.logout("not-a-token").statusCode(204);
    }

    @Test
    void ownerIdleLimitIs30Days() {
        AuthClient.Owner o = client.newOwner();
        clock.advance(Duration.ofDays(30).minusSeconds(1));
        String r2 = refreshOk(o.refresh());
        clock.advance(Duration.ofDays(30));
        client.refresh(r2).statusCode(401);
    }

    @Test
    void ownerSlidesUpTo180DaysThenMustSignInAgain() {
        AuthClient.Owner o = client.newOwner();
        String r = o.refresh();
        for (int i = 0; i < 6; i++) { // day 174
            clock.advance(Duration.ofDays(29));
            r = client.refresh(r).statusCode(200)
                    .body("refreshExpiresAt", equalTo(
                            clock.now().plus(Duration.ofDays(i < 5 ? 30 : 6)).toEpochMilli()))
                    .extract().path("refreshToken");
        }
        clock.advance(Duration.ofDays(6));  // day 180: the absolute cap
        client.refresh(r).statusCode(401);
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);
    }

    @Test
    void salespersonIdleLimitIs14DaysAndCapIs90() {
        StaffFixture s = StaffFixture.create(client);
        clock.advance(Duration.ofDays(14).plusSeconds(1));
        client.refresh(s.refresh).statusCode(401);

        String r = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200)
                .extract().path("refreshToken");
        for (int i = 0; i < 6; i++) { // 78 days after this sign-in
            clock.advance(Duration.ofDays(13));
            r = refreshOk(r);
        }
        clock.advance(Duration.ofDays(12)); // day 90
        client.refresh(r).statusCode(401);
    }

    @Test
    void aSecondShopAppearsInShopIdsAfterRefresh() {
        AuthClient.Owner o = client.newOwner();
        UUID second = UUID.randomUUID();
        given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", second.toString(), "shopName", "Branch 2", "country", "GH"))
                .post("/v1/shops")
                .then().statusCode(201);
        client.refresh(o.refresh()).statusCode(200)
                .body("shopIds", containsInAnyOrder(o.shopId.toString(), second.toString()));
        // The same shop id cannot be added twice.
        given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", second.toString(), "shopName", "Again", "country", "GH"))
                .post("/v1/shops")
                .then().statusCode(409);
    }
}
