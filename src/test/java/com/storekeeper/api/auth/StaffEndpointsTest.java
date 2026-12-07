package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Listing, removing and moving a shop's salespersons. */
@QuarkusTest
class StaffEndpointsTest {

    final AuthClient client = new AuthClient();

    static String staffPath(UUID shop) {
        return "/v1/shops/" + shop + "/staff";
    }

    static ValidatableResponse list(String access, UUID shop) {
        return given().auth().oauth2(access).get(staffPath(shop)).then();
    }

    static ValidatableResponse remove(String access, UUID shop, String userId) {
        return given().auth().oauth2(access).post(staffPath(shop) + "/" + userId + "/remove").then();
    }

    static ValidatableResponse move(String access, UUID shop, String userId, Object toShop) {
        return given().auth().oauth2(access).contentType(ContentType.JSON).body(Map.of("toShopId", toShop.toString()))
                .post(staffPath(shop) + "/" + userId + "/move").then();
    }

    static ValidatableResponse pull(String access, UUID shop) {
        return given().auth().oauth2(access).queryParam("shopId", shop.toString()).get("/v1/sync/pull").then();
    }

    static ValidatableResponse push(StaffFixture s, UUID shop) {
        return given().auth().oauth2(s.access).contentType(ContentType.JSON)
                .body(AuthFlowTest.pushOne(shop, s.deviceId, UUID.fromString(s.userId)))
                .post("/v1/sync/push").then();
    }

    UUID secondShop(StaffFixture s) {
        UUID shop = UUID.randomUUID();
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", shop.toString(), "shopName", "Second", "country", "GH"))
                .post("/v1/shops").then().statusCode(201);
        return shop;
    }

    @Test
    void creatingAShopReturnsATokenThatCoversItAndSignInListsTheShops() {
        AuthClient.Owner o = client.newOwner();
        UUID second = UUID.randomUUID();
        String fresh = given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", second.toString(), "shopName", "Second", "country", "GH"))
                .post("/v1/shops").then().statusCode(201)
                .body("shopId", equalTo(second.toString()))
                .body("shops.size()", equalTo(2))
                .extract().path("accessToken");
        pull(o.access(), second).statusCode(403); // the old token does not name it
        pull(fresh, second).statusCode(200);
        pull(fresh, o.shopId).statusCode(200);

        for (ValidatableResponse r : java.util.List.of(client.login(o.phone, AuthClient.PIN, o.deviceId),
                client.refresh(o.refresh()))) {
            r.statusCode(200).body("shopIds.size()", equalTo(2))
                    .body("shops.find { it.id == '%s' }.name".formatted(second), equalTo("Second"))
                    .body("shops.find { it.id == '%s' }.name".formatted(o.shopId), equalTo("Ama Provisions"))
                    .body("shops.role", contains("owner", "owner"));
        }
    }

    @Test
    void aRenamedShopIsListedByItsSyncedName() {
        AuthClient.Owner o = client.newOwner();
        given().auth().oauth2(o.access()).contentType(ContentType.JSON).body("""
                {"deviceId":"%1$s","batchId":"%1$s","shopId":"%2$s","events":[],"things":[
                 {"id":"%2$s","shopId":"%2$s","deviceId":"%1$s","kind":"shop","at":1796022000000,
                  "changes":{"name":"New name"}}]}""".formatted(o.deviceId, o.shopId))
                .post("/v1/sync/push").then().statusCode(200).body("rejected", empty());
        client.refresh(o.refresh()).statusCode(200).body("shops.name", contains("New name"));
    }

    @Test
    void anEndedSignInCannotGetAFreshTokenByCreatingAShop() {
        AuthClient.Owner o = client.newOwner();
        client.logout(o.refresh()).statusCode(204);
        UUID shop = UUID.randomUUID();
        Map<String, String> body = Map.of("shopId", shop.toString(), "shopName", "Second", "country", "GH");
        given().auth().oauth2(o.access()).contentType(ContentType.JSON).body(body)
                .post("/v1/shops").then().statusCode(401).body("error", equalTo("unauthorized"));
        String again = client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200).extract().path("accessToken");
        given().auth().oauth2(again).contentType(ContentType.JSON).body(body)
                .post("/v1/shops").then().statusCode(201);
    }

    @Test
    void ownerListsTheShopsPeopleAndTheirDevices() {
        StaffFixture s = StaffFixture.create(client);
        list(s.owner.access(), s.owner.shopId).statusCode(200)
                .body("userId", contains((String) s.owner.session.get("userId"), s.userId))
                .body("role", contains("owner", "salesperson"))
                .body("[1].name", equalTo("Kofi"))
                .body("[1].phone", equalTo(s.phone))
                .body("[1].devices.id", contains(s.deviceId.toString()))
                .body("[1].devices[0].lastSeenAt", notNullValue())
                .body("[1].devices[0].revokedAt", nullValue());
    }

    @Test
    void someoneWhoNeverSignedInHasNoDevices() {
        AuthClient.Owner o = client.newOwner();
        given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", AuthClient.newPhone(), "tempPin", StaffFixture.TEMP_PIN))
                .post(staffPath(o.shopId)).then().statusCode(201);
        list(o.access(), o.shopId).statusCode(200).body("[1].devices", empty());
    }

    @Test
    void removingASalespersonEndsTheirAccessAtOnceAndKeepsTheirRecords() {
        StaffFixture s = StaffFixture.create(client);
        push(s, s.owner.shopId).statusCode(200).body("acceptedIds.size()", equalTo(1));
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);

        // The access token is still within its 15 minutes, but sync refuses it.
        push(s, s.owner.shopId).statusCode(403).body("error", equalTo("removed_from_shop"));
        pull(s.access, s.owner.shopId).statusCode(403);
        client.refresh(s.refresh).statusCode(403).body("error", equalTo("removed_from_shop"));
        client.login(s.phone, StaffFixture.NEW_PIN, UUID.randomUUID())
                .statusCode(403).body("error", equalTo("removed_from_shop"));
        client.login(s.owner.phone, AuthClient.PIN, s.deviceId)
                .statusCode(403).body("error", equalTo("device_revoked"));

        list(s.owner.access(), s.owner.shopId).statusCode(200).body("role", contains("owner"));
        pull(s.owner.access(), s.owner.shopId).statusCode(200).body("events.actorId", contains(s.userId));
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(404);
    }

    @Test
    void removingASalespersonDoesNotBlockADeviceTheOwnerAlsoUses() {
        StaffFixture s = StaffFixture.create(client);
        String ownerRefresh = client.login(s.owner.phone, AuthClient.PIN, s.deviceId).statusCode(200)
                .extract().path("refreshToken");
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        client.refresh(s.refresh).statusCode(403).body("error", equalTo("removed_from_shop"));
        client.refresh(ownerRefresh).statusCode(200);
    }

    /** A second salesperson of the shop who signs in on {@code device}: their user id and refresh token. */
    private String[] colleagueOn(StaffFixture s, UUID device) {
        String phone = AuthClient.newPhone();
        String userId = given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Yaw", "phone", phone, "tempPin", StaffFixture.TEMP_PIN))
                .post(staffPath(s.owner.shopId)).then().statusCode(201).extract().path("userId");
        String refresh = client.changePin(phone, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, device)
                .statusCode(200).extract().path("refreshToken");
        return new String[] {userId, refresh};
    }

    private static String devicesOf(String userId) {
        return "find { it.userId == '%s' }.devices.id".formatted(userId);
    }

    @Test
    void aPhoneSharedInTheShopIsListedUnderEachPersonWhoUsesIt() {
        StaffFixture s = StaffFixture.create(client);
        String yaw = colleagueOn(s, s.deviceId)[0];
        list(s.owner.access(), s.owner.shopId).statusCode(200)
                .body(devicesOf(s.userId), contains(s.deviceId.toString()))
                .body(devicesOf(yaw), contains(s.deviceId.toString()))
                // The owner never signed in on it: only their own phone is under them.
                .body(devicesOf((String) s.owner.session.get("userId")), contains(s.owner.deviceId.toString()));
    }

    @Test
    void removingASalespersonOnlyUnlinksThemFromAPhoneAColleagueStillUses() {
        StaffFixture s = StaffFixture.create(client);
        String[] yaw = colleagueOn(s, s.deviceId);
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);

        client.refresh(s.refresh).statusCode(403).body("error", equalTo("removed_from_shop"));
        pull(s.access, s.owner.shopId).statusCode(403).body("error", equalTo("removed_from_shop"));
        // The phone is not blocked: the colleague carries on and the removed person is off it.
        client.refresh(yaw[1]).statusCode(200);
        client.login(s.owner.phone, AuthClient.PIN, UUID.randomUUID()).statusCode(200);
        String d = "find { it.id == '%s' }".formatted(s.deviceId);
        given().auth().oauth2(s.owner.access()).get("/v1/devices").then().statusCode(200)
                .body(d + ".revokedAt", nullValue())
                .body(d + ".users.userId", contains(yaw[0]));
    }

    @Test
    void movingASalespersonSwitchesTheirShop() {
        StaffFixture s = StaffFixture.create(client);
        UUID second = secondShop(s);
        move(s.owner.access(), s.owner.shopId, s.userId, second).statusCode(204);
        pull(s.access, s.owner.shopId).statusCode(403); // old token, old shop
        String fresh = client.refresh(s.refresh).statusCode(200)
                .body("shopIds", contains(second.toString())).extract().path("accessToken");
        pull(fresh, second).statusCode(200);
        pull(fresh, s.owner.shopId).statusCode(403);
        move(s.owner.access(), s.owner.shopId, s.userId, second).statusCode(404);
    }

    @Test
    void aSalespersonMovesOnlyBetweenShopsOfTheSameOwner() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        move(s.owner.access(), s.owner.shopId, s.userId, other.shopId).statusCode(403);
        move(s.owner.access(), s.owner.shopId, s.userId, s.owner.shopId)
                .statusCode(400).body("error", equalTo("invalid_toShopId"));
        move(s.owner.access(), s.owner.shopId, s.userId, "nope").statusCode(400);
        pull(s.access, s.owner.shopId).statusCode(200);
    }

    @Test
    void onlyTheOwnerOfThatShopMayUseTheStaffEndpoints() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        for (String access : java.util.List.of(other.access(), s.access)) {
            list(access, s.owner.shopId).statusCode(403);
            remove(access, s.owner.shopId, s.userId).statusCode(403);
            move(access, s.owner.shopId, s.userId, other.shopId).statusCode(403);
        }
        remove(other.access(), other.shopId, s.userId).statusCode(404); // not their salesperson
        remove(s.owner.access(), s.owner.shopId, (String) s.owner.session.get("userId")).statusCode(404); // an owner
        client.refresh(s.refresh).statusCode(200);
    }

    @Test
    void aBlockedDevicesAccessTokenStopsSyncingAtOnce() {
        StaffFixture s = StaffFixture.create(client);
        pull(s.access, s.owner.shopId).statusCode(200);
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(200).body("deviceBlocked", equalTo(true));
        pull(s.access, s.owner.shopId).statusCode(403);
        push(s, s.owner.shopId).statusCode(403);
    }
}
