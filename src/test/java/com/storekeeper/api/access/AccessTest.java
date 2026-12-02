package com.storekeeper.api.access;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class AccessTest {

    final UUID shopA = UUID.randomUUID();
    final UUID shopB = UUID.randomUUID();

    @Test
    void tokenForTheShopIsAccepted() {
        UUID user = UUID.randomUUID();
        given().auth().oauth2(TestTokens.unregistered(user, Role.SALESPERSON, shopA, shopB))
                .get("/test/access/" + shopA)
                .then().statusCode(200)
                .body("userId", equalTo(user.toString()))
                .body("role", equalTo("salesperson"))
                .body("shops", equalTo(2));
    }

    @Test
    void theSignerPutsTheDeviceInTheToken() {
        UUID user = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        String token = com.storekeeper.api.auth.AccessTokens
                .signToken(user, Role.OWNER, java.util.List.of(shopA), device).token();
        given().auth().oauth2(token)
                .get("/test/access/" + shopA)
                .then().statusCode(200)
                .body("role", equalTo("owner"))
                .body("deviceId", equalTo(device.toString()));
    }

    @Test
    void tokenWithoutDeviceIs401() {
        String token = io.smallrye.jwt.build.Jwt.issuer("storekeeper")
                .claim("userId", UUID.randomUUID().toString()).claim("role", "owner")
                .claim("shopIds", java.util.List.of(shopA.toString())).sign();
        given().auth().oauth2(token).get("/test/access/" + shopA).then().statusCode(401);
    }

    @Test
    void shopNotInTheTokenIs403() {
        given().auth().oauth2(TestTokens.owner(shopA))
                .get("/test/access/" + shopB)
                .then().statusCode(403);
    }

    @Test
    void noTokenIs401() {
        given().get("/test/access/" + shopA).then().statusCode(401);
    }

    @Test
    void unknownRoleIs401() {
        given().auth().oauth2(TestTokens.withRawRole(UUID.randomUUID(), "admin", shopA))
                .get("/test/access/" + shopA)
                .then().statusCode(401);
    }

    @Test
    void tokenSignedWithAnotherKeyIs401() {
        String forged = TestTokens.owner(shopA);
        String[] parts = forged.split("\\.");
        String tampered = parts[0] + "." + parts[1] + "." + new StringBuilder(parts[2]).reverse();
        given().auth().oauth2(tampered).get("/test/access/" + shopA).then().statusCode(401);
    }
}
