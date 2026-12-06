package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.TestPlans;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Why access was lost: {@code removed_from_shop}, {@code moved_shop} and {@code device_revoked},
 * on sync, refresh and sign-in, on every later call and not only the first.
 */
@QuarkusTest
class AccessReasonsTest {

    final AuthClient client = new AuthClient();

    static ValidatableResponse pull(String access, UUID shop) {
        return StaffEndpointsTest.pull(access, shop);
    }

    static ValidatableResponse push(String access, UUID shop, StaffFixture s) {
        return given().auth().oauth2(access).contentType(ContentType.JSON)
                .body(AuthFlowTest.pushOne(shop, s.deviceId, UUID.fromString(s.userId)))
                .post("/v1/sync/push").then();
    }

    /** 403 with exactly {@code error} and {@code message}, and no PIN or phone in the body. */
    static void refused(ValidatableResponse r, String code, StaffFixture s) {
        String body = r.statusCode(403).body("error", equalTo(code)).extract().asString();
        assertEquals(Set.of("error", "message"), r.extract().jsonPath().getMap("").keySet(), body);
        assertNoSecrets(body, s);
    }

    static void assertNoSecrets(String body, StaffFixture s) {
        for (String secret : List.of(s.phone, s.phone.substring(1), s.owner.phone, s.owner.phone.substring(1),
                StaffFixture.NEW_PIN, StaffFixture.TEMP_PIN, AuthClient.PIN)) {
            assertFalse(body.contains(secret), "the answer leaks a PIN or phone: " + body);
        }
    }

    UUID secondShop(StaffFixture s, String name) {
        UUID shop = UUID.randomUUID();
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", shop.toString(), "shopName", name, "country", "GH"))
                .post("/v1/shops").then().statusCode(201);
        return shop;
    }

    // ---------------------------------------------------------------- removed_from_shop

    @Test
    void aRemovedSalespersonHearsRemovedFromShopOnSyncEveryTime() {
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        for (int i = 0; i < 2; i++) {
            refused(push(s.access, s.owner.shopId, s), "removed_from_shop", s);
            refused(pull(s.access, s.owner.shopId), "removed_from_shop", s);
        }
        // The batch was refused before anything was stored.
        pull(s.owner.access(), s.owner.shopId).statusCode(200).body("events", empty());
    }

    @Test
    void aRemovedSalespersonHearsRemovedFromShopOnRefreshEveryTime() {
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        for (int i = 0; i < 2; i++) {
            refused(client.refresh(s.refresh), "removed_from_shop", s);
            refused(client.refresh(s.refresh, s.deviceId), "removed_from_shop", s);
        }
    }

    @Test
    void aRemovedSalespersonHearsRemovedFromShopOnSignInOnlyAfterTheRightPin() {
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);

        // A wrong PIN gets the same answer as a number nobody has: nothing tells it was removed.
        String wrong = client.login(s.phone, "111111", s.deviceId).statusCode(401)
                .body("error", equalTo("invalid_credentials")).extract().asString();
        String unknown = client.login(AuthClient.newPhone(), "111111", UUID.randomUUID()).statusCode(401)
                .extract().asString();
        assertEquals(unknown, wrong);
        client.changePin(s.phone, "111111", "222222", UUID.randomUUID()).statusCode(401)
                .body("error", equalTo("invalid_credentials"));

        // The right PIN, on their own phone (blocked by the removal) and on a new one, every time.
        refused(client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId), "removed_from_shop", s);
        refused(client.login(s.phone, StaffFixture.NEW_PIN, UUID.randomUUID()), "removed_from_shop", s);
        refused(client.changePin(s.phone, StaffFixture.NEW_PIN, "482910", UUID.randomUUID()),
                "removed_from_shop", s);
        // Refused change-pin kept the old PIN.
        refused(client.login(s.phone, StaffFixture.NEW_PIN, UUID.randomUUID()), "removed_from_shop", s);
    }

    // ---------------------------------------------------------------- moved_shop

    @Test
    void aMovedSalespersonHearsMovedShopWithTheTargetOnEverySyncToTheOldShop() {
        StaffFixture s = StaffFixture.create(client);
        UUID second = secondShop(s, "Kumasi Branch");
        StaffEndpointsTest.move(s.owner.access(), s.owner.shopId, s.userId, second).statusCode(204);

        // The old token still lists the old shop.
        for (ValidatableResponse r : List.of(pull(s.access, s.owner.shopId), push(s.access, s.owner.shopId, s))) {
            moved(r, second, "Kumasi Branch", s);
        }
        pull(s.owner.access(), s.owner.shopId).statusCode(200).body("events", empty());

        // Refresh and sign-in succeed with the new shop; the new token no longer lists the old one.
        String fresh = client.refresh(s.refresh).statusCode(200)
                .body("shopIds", contains(second.toString())).extract().path("accessToken");
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200)
                .body("shopIds", contains(second.toString()));
        for (int i = 0; i < 2; i++) {
            moved(pull(fresh, s.owner.shopId), second, "Kumasi Branch", s);
            moved(push(fresh, s.owner.shopId, s), second, "Kumasi Branch", s);
        }
        pull(fresh, second).statusCode(200);
    }

    static void moved(ValidatableResponse r, UUID to, String name, StaffFixture s) {
        String body = r.statusCode(403).body("error", equalTo("moved_shop"))
                .body("toShopId", equalTo(to.toString())).body("toShopName", equalTo(name)).extract().asString();
        assertEquals(Set.of("error", "message", "toShopId", "toShopName"),
                r.extract().jsonPath().getMap("").keySet(), body);
        assertNoSecrets(body, s);
    }

    @Test
    void aShopThatWasNeverTheirsStaysForbidden() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        pull(s.access, other.shopId).statusCode(403).body("error", equalTo("forbidden"));
        pull(s.owner.access(), other.shopId).statusCode(403).body("error", equalTo("forbidden"));
        pull(s.access, s.owner.shopId).statusCode(200);
    }

    // ---------------------------------------------------------------- device_revoked

    @Test
    void aPhoneTheOwnerRemovedHearsDeviceRevokedOnSyncRefreshAndSignIn() {
        StaffFixture s = StaffFixture.create(client);
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/remove")
                .then().statusCode(204);
        for (int i = 0; i < 2; i++) {
            refused(pull(s.access, s.owner.shopId), "device_revoked", s);
            refused(push(s.access, s.owner.shopId, s), "device_revoked", s);
            refused(client.refresh(s.refresh), "device_revoked", s);
            refused(client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId), "device_revoked", s);
        }
        pull(s.owner.access(), s.owner.shopId).statusCode(200).body("events", empty());
    }

    @Test
    void aBlockedPhoneHearsDeviceRevokedOnSyncAndRefresh() {
        StaffFixture s = StaffFixture.create(client);
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(200).body("deviceBlocked", equalTo(true));
        refused(pull(s.access, s.owner.shopId), "device_revoked", s);
        refused(client.refresh(s.refresh), "device_revoked", s);
    }

    @Test
    void aPlainSignOutStillGetsInvalidRefresh() {
        StaffFixture s = StaffFixture.create(client);
        client.logout(s.refresh).statusCode(204);
        client.refresh(s.refresh).statusCode(401).body("error", equalTo("invalid_refresh"));
    }

    // ---------------------------------------------------------------- plan refusals unchanged

    @Test
    void planRefusalsAreUnchanged() {
        AuthClient.Owner o = client.newOwner();
        UUID ownerId = PlansAuthTest.owner(o);
        Map<String, String> shop = Map.of("shopId", UUID.randomUUID().toString(), "shopName", "Two", "country", "GH");

        TestPlans.give(ownerId, TestPlans.allBut(Capability.MANAGE_SHOPS), "{}");
        ValidatableResponse r = given().auth().oauth2(o.access()).contentType(ContentType.JSON).body(shop)
                .post("/v1/shops").then().statusCode(403).body("error", equalTo("not_in_plan"));
        assertEquals(Set.of("error"), r.extract().jsonPath().getMap("").keySet());

        TestPlans.give(ownerId, "\"all\"", "{\"max_shops\": 1}");
        r = given().auth().oauth2(o.access()).contentType(ContentType.JSON).body(shop)
                .post("/v1/shops").then().statusCode(403).body("error", equalTo("limit_reached"));
        assertEquals(Set.of("error"), r.extract().jsonPath().getMap("").keySet());
    }
}
