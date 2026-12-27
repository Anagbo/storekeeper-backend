package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Staff with temp PINs, the owner-only endpoints, and device revocation. */
@QuarkusTest
class StaffAndDevicesTest {

    final AuthClient client = new AuthClient();

    @Test
    void tempPinMustBeChangedAtFirstSignIn() {
        StaffFixture s = new StaffFixture();
        s.owner = client.newOwner();
        s.phone = AuthClient.newPhone();
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", s.phone, "tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + s.owner.shopId + "/staff")
                .then().statusCode(201);
        UUID device = UUID.randomUUID();
        client.login(s.phone, StaffFixture.TEMP_PIN, device)
                .statusCode(403).body("error", equalTo("pin_change_required"));
        client.changePin(s.phone, StaffFixture.TEMP_PIN, StaffFixture.TEMP_PIN, device).statusCode(400);
        client.changePin(s.phone, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, device)
                .statusCode(200)
                .body("role", equalTo("salesperson"))
                .body("shopIds", contains(s.owner.shopId.toString()));
        client.login(s.phone, StaffFixture.NEW_PIN, device).statusCode(200);
        client.login(s.phone, StaffFixture.TEMP_PIN, device).statusCode(401);
    }

    @Test
    void ownerResetsASalespersonPinWhichMustBeChangedAgain() {
        StaffFixture s = StaffFixture.create(client);
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("tempPin", "777333"))
                .post("/v1/shops/" + s.owner.shopId + "/staff/" + s.userId + "/reset-pin")
                .then().statusCode(204);
        client.refresh(s.refresh).statusCode(401); // the reset ends their sessions
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(401);
        client.login(s.phone, "777333", s.deviceId).statusCode(403).body("error", equalTo("pin_change_required"));
        client.changePin(s.phone, "777333", "246810", s.deviceId).statusCode(200);
    }

    @Test
    void anAccountIsAnOwnerOrASalespersonNeverBoth() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        for (String taken : java.util.List.of(s.owner.phone, other.phone, s.phone)) {
            given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                    .body(Map.of("name", "Kofi", "phone", taken, "tempPin", StaffFixture.TEMP_PIN))
                    .post("/v1/shops/" + s.owner.shopId + "/staff")
                    .then().statusCode(409).body("error", equalTo("phone_in_use"));
        }
        client.register(s.phone, AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(409).body("error", equalTo("registration_failed"));
    }

    @Test
    void anOwnerCannotResetSomeoneOutsideTheirShop() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        given().auth().oauth2(other.access()).contentType(ContentType.JSON)
                .body(Map.of("tempPin", "777333"))
                .post("/v1/shops/" + s.owner.shopId + "/staff/" + s.userId + "/reset-pin")
                .then().statusCode(403);
        given().auth().oauth2(other.access()).contentType(ContentType.JSON)
                .body(Map.of("tempPin", "777333"))
                .post("/v1/shops/" + other.shopId + "/staff/" + s.userId + "/reset-pin")
                .then().statusCode(404);
    }

    @Test
    void aSalespersonIsRefusedEveryOwnerEndpoint() {
        StaffFixture s = StaffFixture.create(client);
        String shop = s.owner.shopId.toString();
        given().auth().oauth2(s.access).contentType(ContentType.JSON)
                .body(Map.of("shopId", UUID.randomUUID().toString(), "shopName", "Mine", "country", "GH"))
                .post("/v1/shops").then().statusCode(403);
        given().auth().oauth2(s.access).contentType(ContentType.JSON)
                .body(Map.of("name", "X", "phone", AuthClient.newPhone(), "tempPin", "123456"))
                .post("/v1/shops/" + shop + "/staff").then().statusCode(403);
        given().auth().oauth2(s.access).contentType(ContentType.JSON)
                .body(Map.of("tempPin", "123456"))
                .post("/v1/shops/" + shop + "/staff/" + s.userId + "/reset-pin").then().statusCode(403);
        given().auth().oauth2(s.access).get("/v1/devices").then().statusCode(403);
        given().auth().oauth2(s.access).contentType(ContentType.JSON)
                .post("/v1/devices/" + s.owner.deviceId + "/revoke").then().statusCode(403);
        client.recover(s.phone, "AAAA-BBBB-CCCC", "135790", s.deviceId).statusCode(401);
    }

    @Test
    void aSalespersonCannotReadOwnerOnlyData() {
        StaffFixture s = StaffFixture.create(client);
        UUID product = UUID.randomUUID();
        String batch = """
                {"deviceId":"%s","batchId":"%s","shopId":"%s","events":[],"things":[
                 {"id":"%s","shopId":"%s","deviceId":"%s","kind":"product","at":1796022000000,
                  "changes":{"name":"Milo 400g","defaultPricePesewas":1200,"cost_price_pesewas":900}}]}"""
                .formatted(s.owner.deviceId, UUID.randomUUID(), s.owner.shopId, product, s.owner.shopId,
                        s.owner.deviceId);
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body(batch)
                .post("/v1/sync/push").then().statusCode(200);
        given().auth().oauth2(s.access).queryParam("shopId", s.owner.shopId.toString())
                .get("/v1/sync/pull")
                .then().statusCode(200)
                .body("things.find { it.id == '%s' }.data.defaultPricePesewas".formatted(product), equalTo(1200))
                .body("things.find { it.id == '%s' }.data".formatted(product), not(hasKey("cost_price_pesewas")));
        given().auth().oauth2(s.owner.access()).queryParam("shopId", s.owner.shopId.toString())
                .get("/v1/sync/pull")
                .then().statusCode(200)
                .body("things.find { it.id == '%s' }.data.cost_price_pesewas".formatted(product), equalTo(900));
    }

    @Test
    void ownerListsAndRevokesDevices() {
        StaffFixture s = StaffFixture.create(client);
        given().auth().oauth2(s.owner.access()).get("/v1/devices")
                .then().statusCode(200)
                .body("id", hasItems(s.owner.deviceId.toString(), s.deviceId.toString()))
                .body("find { it.id == '%s' }.users.userId".formatted(s.deviceId), contains(s.userId))
                .body("find { it.id == '%s' }.users[0].role".formatted(s.deviceId), equalTo("salesperson"));

        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(200)
                .body("endedSessionsFor", contains(s.userId))
                .body("deviceBlocked", equalTo(true));
        client.refresh(s.refresh).statusCode(403).body("error", equalTo("device_revoked"));
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId)
                .statusCode(403).body("error", equalTo("device_revoked"));
        given().auth().oauth2(s.owner.access()).get("/v1/devices")
                .then().body("find { it.id == '%s' }.revokedAt".formatted(s.deviceId), notNullValue());
        // A fresh device id signs in again.
        client.login(s.phone, StaffFixture.NEW_PIN, UUID.randomUUID()).statusCode(200);
    }

    // ---- a refused sign-in on a revoked device keeps nothing

    /** A salesperson with a blocked phone; returns its id. */
    UUID revokedDevice(StaffFixture s) {
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(200).body("deviceBlocked", equalTo(true));
        return s.deviceId;
    }

    @Test
    void recoveryOnARevokedDeviceKeepsTheRecoveryCode() {
        StaffFixture s = StaffFixture.create(client);
        UUID revoked = revokedDevice(s);
        String code = (String) s.owner.session.get("recoveryCode");
        client.recover(s.owner.phone, code, "715284", revoked)
                .statusCode(403).body("error", equalTo("device_revoked"));
        // The code still works, the PIN is unchanged and the owner's sessions live on.
        client.refresh(s.owner.refresh()).statusCode(200).body("needsRecoveryCode", equalTo(false));
        client.recover(s.owner.phone, code, "715284", s.owner.deviceId).statusCode(200)
                .body("recoveryCode", notNullValue());
    }

    @Test
    void pinChangeOnARevokedDeviceChangesNothing() {
        StaffFixture s = StaffFixture.create(client);
        UUID revoked = revokedDevice(s);
        client.changePin(s.owner.phone, AuthClient.PIN, "715284", revoked)
                .statusCode(403).body("error", equalTo("device_revoked"));
        client.refresh(s.owner.refresh()).statusCode(200);
        client.login(s.owner.phone, AuthClient.PIN, s.owner.deviceId).statusCode(200);
        client.login(s.owner.phone, "715284", s.owner.deviceId).statusCode(401);
    }

    @Test
    void registrationOnARevokedDeviceCreatesNothing() {
        StaffFixture s = StaffFixture.create(client);
        UUID revoked = revokedDevice(s);
        String phone = AuthClient.newPhone();
        UUID shop = UUID.randomUUID();
        client.register(phone, AuthClient.PIN, shop, revoked)
                .statusCode(403).body("error", equalTo("device_revoked"));
        client.login(phone, AuthClient.PIN, UUID.randomUUID()).statusCode(401);
        client.register(phone, AuthClient.PIN, shop, UUID.randomUUID()).statusCode(201);
    }

    @Test
    void anOwnerSeesNoOtherOwnersDevices() {
        AuthClient.Owner a = client.newOwner();
        AuthClient.Owner b = client.newOwner();
        given().auth().oauth2(a.access()).get("/v1/devices")
                .then().statusCode(200).body("id", not(hasItem(b.deviceId.toString())));
        given().auth().oauth2(a.access()).post("/v1/devices/" + b.deviceId + "/revoke").then().statusCode(404);
        client.refresh(b.refresh()).statusCode(200);
    }

    // ---- shared devices: a till phone used by several people

    /** The owner also signs in on the salesperson's phone; returns the owner's refresh token there. */
    String ownerOnSharedDevice(StaffFixture s) {
        return client.login(s.owner.phone, AuthClient.PIN, s.deviceId).statusCode(200)
                .body("deviceId", equalTo(s.deviceId.toString()))
                .extract().path("refreshToken");
    }

    @Test
    void twoUsersOnOneDeviceEachGetTheirOwnTokensAndFamilies() {
        StaffFixture s = StaffFixture.create(client);
        String ownerRefresh = ownerOnSharedDevice(s);
        String ownerId = (String) s.owner.session.get("userId");

        client.refresh(ownerRefresh).statusCode(200).body("userId", equalTo(ownerId)).body("role", equalTo("owner"));
        String staffNext = client.refresh(s.refresh).statusCode(200)
                .body("userId", equalTo(s.userId)).body("role", equalTo("salesperson"))
                .extract().path("refreshToken");
        // Reusing the salesperson's old token ends only the salesperson's family.
        client.refresh(s.refresh).statusCode(401);
        client.refresh(staffNext).statusCode(401);
        client.login(s.owner.phone, AuthClient.PIN, s.deviceId).statusCode(200);

        given().auth().oauth2(s.owner.access()).get("/v1/devices")
                .then().statusCode(200)
                .body("findAll { it.id == '%s' }.size()".formatted(s.deviceId), equalTo(1))
                .body("find { it.id == '%s' }.users.userId".formatted(s.deviceId),
                        containsInAnyOrder(ownerId, s.userId));
    }

    @Test
    void revokingADeviceSharedWithinOneShopEndsEveryonesSessionsAndBlocksIt() {
        StaffFixture s = StaffFixture.create(client);
        String ownerRefresh = ownerOnSharedDevice(s);
        String ownerId = (String) s.owner.session.get("userId");
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(200)
                .body("endedSessionsFor", containsInAnyOrder(ownerId, s.userId))
                .body("deviceBlocked", equalTo(true));
        client.refresh(ownerRefresh).statusCode(403).body("error", equalTo("device_revoked"));
        client.refresh(s.refresh).statusCode(403).body("error", equalTo("device_revoked"));
        client.login(s.owner.phone, AuthClient.PIN, s.deviceId).statusCode(403).body("error", equalTo("device_revoked"));
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(403).body("error", equalTo("device_revoked"));
        client.refresh(s.owner.refresh()).statusCode(200); // the owner's own phone is untouched
    }

    @Test
    void anOwnerOfAnotherShopCannotSeeOrRevokeTheDevice() {
        StaffFixture s = StaffFixture.create(client);
        ownerOnSharedDevice(s);
        AuthClient.Owner other = client.newOwner();
        given().auth().oauth2(other.access()).get("/v1/devices")
                .then().statusCode(200)
                .body("id", not(hasItem(s.deviceId.toString())))
                .body("id", not(hasItem(s.owner.deviceId.toString())));
        given().auth().oauth2(other.access()).post("/v1/devices/" + s.deviceId + "/revoke").then().statusCode(404);
        client.refresh(s.refresh).statusCode(200);
    }

    @Test
    void anOwnerSeesOnlyTheirOwnShopsUsersOnADeviceSharedAcrossShops() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        client.login(other.phone, AuthClient.PIN, s.deviceId).statusCode(200);
        String otherId = (String) other.session.get("userId");
        given().auth().oauth2(s.owner.access()).get("/v1/devices")
                .then().statusCode(200)
                .body("find { it.id == '%s' }.users.userId".formatted(s.deviceId), contains(s.userId));
        given().auth().oauth2(other.access()).get("/v1/devices")
                .then().statusCode(200)
                .body("find { it.id == '%s' }.users.userId".formatted(s.deviceId), contains(otherId));
    }

    // ---- signedInUserId: of the owner's shops' users on a device, the one who signed in last

    /** Asserts what the owner's list says about one device; {@code users} latest sign-in first. */
    void assertSignedIn(String ownerAccess, UUID device, String signedIn, String... users) {
        String d = "find { it.id == '%s' }".formatted(device);
        given().auth().oauth2(ownerAccess).get("/v1/devices")
                .then().statusCode(200)
                .body(d + ".signedInUserId", equalTo(signedIn))
                .body(d + ".users.userId", contains(users));
    }

    @Test
    void theOnlyUserOfADeviceIsSignedInOnIt() {
        StaffFixture s = StaffFixture.create(client);
        assertSignedIn(s.owner.access(), s.deviceId, s.userId, s.userId);
    }

    @Test
    void ofTwoUsersTheLaterSignInIsSignedInAndBothStayListed() {
        StaffFixture s = StaffFixture.create(client);
        String ownerId = (String) s.owner.session.get("userId");
        ownerOnSharedDevice(s);
        assertSignedIn(s.owner.access(), s.deviceId, ownerId, ownerId, s.userId);
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200);
        assertSignedIn(s.owner.access(), s.deviceId, s.userId, s.userId, ownerId);
    }

    @Test
    void aLaterSignInFromOutsideTheOwnersShopsIsIgnored() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        client.login(other.phone, AuthClient.PIN, s.deviceId).statusCode(200);
        assertSignedIn(s.owner.access(), s.deviceId, s.userId, s.userId);
        String otherId = (String) other.session.get("userId");
        assertSignedIn(other.access(), s.deviceId, otherId, otherId);
    }

    /** A listed device has at least one user of the owner's shops; with none it is left out. */
    @Test
    void aRemovedSalespersonIsNeverNamedAsSignedIn() {
        StaffFixture s = StaffFixture.create(client);
        String ownerId = (String) s.owner.session.get("userId");
        UUID ownPhone = UUID.randomUUID();
        client.login(s.phone, StaffFixture.NEW_PIN, ownPhone).statusCode(200);
        ownerOnSharedDevice(s);
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200);
        given().auth().oauth2(s.owner.access())
                .post("/v1/shops/" + s.owner.shopId + "/staff/" + s.userId + "/remove")
                .then().statusCode(204);
        assertSignedIn(s.owner.access(), s.deviceId, ownerId, ownerId);
        given().auth().oauth2(s.owner.access()).get("/v1/devices")
                .then().statusCode(200).body("id", not(hasItem(ownPhone.toString())));
    }

    @Test
    void revokingADeviceSharedAcrossShopsEndsOnlyTheCallersSessions() {
        StaffFixture s = StaffFixture.create(client);
        String ownerRefresh = ownerOnSharedDevice(s);
        String ownerId = (String) s.owner.session.get("userId");
        AuthClient.Owner other = client.newOwner();
        String otherRefresh = client.login(other.phone, AuthClient.PIN, s.deviceId).statusCode(200)
                .extract().path("refreshToken");

        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(200)
                .body("endedSessionsFor", containsInAnyOrder(ownerId, s.userId))
                .body("deviceBlocked", equalTo(false));
        // Shop A's users are signed out of that device.
        client.refresh(ownerRefresh).statusCode(401);
        client.refresh(s.refresh).statusCode(401);
        // Shop B's user keeps a working session, and the device is not blocked.
        client.refresh(otherRefresh).statusCode(200);
        client.login(other.phone, AuthClient.PIN, s.deviceId).statusCode(200);
        given().auth().oauth2(other.access()).get("/v1/devices")
                .then().statusCode(200)
                .body("find { it.id == '%s' }.revokedAt".formatted(s.deviceId), nullValue());
    }

    @Test
    void anOwnerWithNoUserOnTheDeviceGets404AndChangesNothing() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        given().auth().oauth2(other.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(404);
        given().auth().oauth2(other.access()).post("/v1/devices/" + UUID.randomUUID() + "/revoke")
                .then().statusCode(404);
        client.refresh(s.refresh).statusCode(200);
    }

    @Test
    void aSalespersonCannotListOrRevokeTheirOwnSharedDevice() {
        StaffFixture s = StaffFixture.create(client);
        ownerOnSharedDevice(s);
        given().auth().oauth2(s.access).get("/v1/devices").then().statusCode(403);
        given().auth().oauth2(s.access).post("/v1/devices/" + s.deviceId + "/revoke").then().statusCode(403);
        client.refresh(s.refresh).statusCode(200);
    }
}
