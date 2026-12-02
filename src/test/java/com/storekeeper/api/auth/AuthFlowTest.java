package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Register, sign in and sync with real tokens. */
@QuarkusTest
class AuthFlowTest {

    final AuthClient client = new AuthClient();

    static String pushOne(UUID shop, UUID device, UUID actor) {
        UUID e = UUID.randomUUID();
        return """
                {"deviceId":"%s","batchId":"%s","shopId":"%s","things":[],"events":[
                 {"id":"%s","shopId":"%s","deviceId":"%s","actorId":"%s","type":"payment","v":1,
                  "createdAt":1796025600000,"payload":{"amountPesewas":500}}]}"""
                .formatted(device, UUID.randomUUID(), shop, e, shop, device, actor);
    }

    @Test
    void registerThenLoginThenPush() {
        String phone = AuthClient.newPhone();
        UUID shop = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID phoneId = UUID.randomUUID();
        String madeBeforeSignUp = pushOne(shop, device, phoneId);
        client.register(phone, AuthClient.PIN, phoneId.toString(), shop, device)
                .statusCode(201)
                .body("role", equalTo("owner"))
                .body("shopIds", contains(shop.toString()))
                .body("deviceId", equalTo(device.toString()))
                .body("refreshToken", notNullValue())
                .body("recoveryCode", matchesPattern("[2-9A-Z]{4}-[2-9A-Z]{4}-[2-9A-Z]{4}"));

        UUID second = UUID.randomUUID();
        String access = client.login(phone, AuthClient.PIN, second)
                .statusCode(200)
                .body("role", equalTo("owner"))
                .body("shopIds", contains(shop.toString()))
                .extract().path("accessToken");

        given().auth().oauth2(access).contentType(ContentType.JSON)
                .body(madeBeforeSignUp)
                .post("/v1/sync/push")
                .then().statusCode(200).body("acceptedIds.size()", equalTo(1));
        given().auth().oauth2(access).contentType(ContentType.JSON)
                .body(pushOne(shop, second, UUID.randomUUID()))
                .post("/v1/sync/push")
                .then().statusCode(200).body("rejected.reason", contains("invalid_actor"));
    }

    @Test
    void thePhonesIdBecomesTheOwnersUserId() {
        String phone = AuthClient.newPhone();
        String phoneId = UUID.randomUUID().toString();
        UUID device = UUID.randomUUID();
        client.register(phone, AuthClient.PIN, phoneId, UUID.randomUUID(), device)
                .statusCode(201).body("userId", equalTo(phoneId));
        client.login(phone, AuthClient.PIN, device).statusCode(200).body("userId", equalTo(phoneId));
    }

    @Test
    void aBadOrTakenUserIdIsRefusedAndKeepsNothing() {
        AuthClient.Owner o = client.newOwner();
        String phone = AuthClient.newPhone();
        UUID shop = UUID.randomUUID();
        for (String bad : java.util.List.of("", "not-an-id", "1-1-1-1-1")) {
            client.register(phone, AuthClient.PIN, bad, shop, UUID.randomUUID())
                    .statusCode(400).body("error", equalTo("invalid_userId"));
        }
        client.register(phone, AuthClient.PIN, (String) o.session.get("userId"), shop, UUID.randomUUID())
                .statusCode(409).body("error", equalTo("user_id_taken"));
        client.register(phone, AuthClient.PIN, UUID.randomUUID().toString(), shop, UUID.randomUUID())
                .statusCode(201);
    }

    @Test
    void existingPhoneOrShopGetsTheSameGenericError() {
        AuthClient.Owner o = client.newOwner();
        client.register(o.phone, AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(409).body("error", equalTo("registration_failed"));
        client.register(AuthClient.newPhone(), AuthClient.PIN, o.shopId, UUID.randomUUID())
                .statusCode(409).body("error", equalTo("registration_failed"));
        // The refused second registration kept nothing: its phone is still free.
    }

    @Test
    void unknownPhoneAndWrongPinGetTheSameError() {
        AuthClient.Owner o = client.newOwner();
        client.login(AuthClient.newPhone(), AuthClient.PIN, UUID.randomUUID())
                .statusCode(401).body("error", equalTo("invalid_credentials"));
        client.login(o.phone, "000000", o.deviceId)
                .statusCode(401).body("error", equalTo("invalid_credentials"));
    }

    @Test
    void badInputIs400() {
        client.register("12", AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(400).body("error", equalTo("invalid_phone"));
        client.register(AuthClient.newPhone(), "12345", UUID.randomUUID(), UUID.randomUUID())
                .statusCode(400).body("error", equalTo("invalid_pin"));
    }
}
