package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Calls every sign-in endpoint with the request in {@code contract/auth/} and checks that the
 * answer has exactly the fixture's status, field names and JSON types (values may differ).
 * Ids, phones, PINs and tokens in a fixture request are swapped for live ones before the call.
 * Request fixtures must name exactly the fields the server reads ({@link AuthApi}).
 */
@QuarkusTest
class AuthContractTest {

    static final ObjectMapper JSON = new ObjectMapper();

    final AuthClient client = new AuthClient();

    // ---------------------------------------------------------------- endpoints

    @Test
    void registerShop() {
        ObjectNode f = load("register-shop.json");
        ObjectNode req = request(f, AuthApi.RegisterShop.class);
        req.put("phone", AuthClient.newPhone());
        req.put("userId", UUID.randomUUID().toString());
        req.put("shopId", UUID.randomUUID().toString());
        req.put("deviceId", UUID.randomUUID().toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void userIdTaken() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("errors/user_id_taken.json");
        ObjectNode req = request(f, AuthApi.RegisterShop.class);
        req.put("phone", AuthClient.newPhone());
        req.put("userId", (String) o.session.get("userId"));
        req.put("shopId", UUID.randomUUID().toString());
        req.put("deviceId", UUID.randomUUID().toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void login() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("login.json");
        ObjectNode req = request(f, AuthApi.Login.class);
        req.put("phone", o.phone);
        req.put("pin", AuthClient.PIN);
        req.put("deviceId", o.deviceId.toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void refresh() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("refresh.json");
        ObjectNode req = request(f, AuthApi.RefreshRequest.class);
        req.put("refreshToken", o.refresh());
        req.put("deviceId", o.deviceId.toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void logout() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("logout.json");
        ObjectNode req = request(f, AuthApi.LogoutRequest.class);
        req.put("refreshToken", o.refresh());
        req.put("deviceId", o.deviceId.toString());
        check(f, call(f, null, req, Map.of()));
        // An app that sends no unlinkDevice still gets the same answer.
        String again = client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200).extract().path("refreshToken");
        req.put("refreshToken", again);
        req.remove("unlinkDevice");
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void logoutAndUnlink() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("logout-unlink.json");
        ObjectNode req = request(f, AuthApi.LogoutRequest.class);
        req.put("refreshToken", o.refresh());
        req.put("deviceId", o.deviceId.toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void recoverOwnerPin() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("recover-owner-pin.json");
        ObjectNode req = request(f, AuthApi.RecoverOwnerPin.class);
        req.put("phone", o.phone);
        req.put("recoveryCode", (String) o.session.get("recoveryCode"));
        req.put("deviceId", o.deviceId.toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void changePinOfANewSalesperson() {
        AuthClient.Owner o = client.newOwner();
        String phone = AuthClient.newPhone();
        given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", phone, "tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + o.shopId + "/staff").then().statusCode(201);
        ObjectNode f = load("change-pin.json");
        ObjectNode req = request(f, AuthApi.ChangePin.class);
        req.put("phone", phone);
        req.put("pin", StaffFixture.TEMP_PIN);
        req.put("newPin", StaffFixture.NEW_PIN);
        req.put("deviceId", UUID.randomUUID().toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void newRecoveryCode() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("new-recovery-code.json");
        ObjectNode req = request(f, AuthApi.NewRecoveryCode.class);
        req.put("pin", AuthClient.PIN);
        check(f, call(f, o.access(), req, Map.of()));
    }

    @Test
    void addShop() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("shops.json");
        ObjectNode req = request(f, AuthApi.NewShop.class);
        req.put("shopId", UUID.randomUUID().toString());
        check(f, call(f, o.access(), req, Map.of()));
    }

    @Test
    void addStaff() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("staff-create.json");
        ObjectNode req = request(f, AuthApi.NewStaff.class);
        req.put("phone", AuthClient.newPhone());
        check(f, call(f, o.access(), req, Map.of("shopId", o.shopId.toString())));
    }

    @Test
    void addARemovedSalespersonAgain() {
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        ObjectNode f = load("staff-readd.json");
        ObjectNode req = request(f, AuthApi.NewStaff.class);
        req.put("phone", s.phone);
        Response res = call(f, s.owner.access(), req, Map.of("shopId", s.owner.shopId.toString()));
        check(f, res);
        assertEquals(s.userId, res.path("userId"), "the account keeps its id");
    }

    @Test
    void phoneInUse() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("errors/phone_in_use.json");
        ObjectNode req = request(f, AuthApi.NewStaff.class);
        req.put("phone", o.phone);
        check(f, call(f, o.access(), req, Map.of("shopId", o.shopId.toString())));
    }

    @Test
    void listStaff() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("staff-list.json");
        check(f, call(f, s.owner.access(), null, Map.of("shopId", s.owner.shopId.toString())));
    }

    @Test
    void removeStaff() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("staff-remove.json");
        check(f, call(f, s.owner.access(), null,
                Map.of("shopId", s.owner.shopId.toString(), "userId", s.userId)));
    }

    @Test
    void moveStaff() {
        StaffFixture s = StaffFixture.create(client);
        UUID second = UUID.randomUUID();
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", second.toString(), "shopName", "Second", "country", "GH"))
                .post("/v1/shops").then().statusCode(201);
        ObjectNode f = load("staff-move.json");
        ObjectNode req = request(f, AuthApi.MoveStaff.class);
        req.put("toShopId", second.toString());
        check(f, call(f, s.owner.access(), req, Map.of("shopId", s.owner.shopId.toString(), "userId", s.userId)));
    }

    @Test
    void resetStaffPin() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("staff-reset-pin.json");
        ObjectNode req = request(f, AuthApi.ResetPin.class);
        check(f, call(f, s.owner.access(), req, Map.of("shopId", s.owner.shopId.toString(), "userId", s.userId)));
    }

    @Test
    void devices() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("devices.json");
        check(f, call(f, o.access(), null, Map.of()));
    }

    @Test
    void revokeDevice() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("device-revoke.json");
        check(f, call(f, s.owner.access(), null, Map.of("id", s.deviceId.toString())));
    }

    @Test
    void removeDevice() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("device-remove.json");
        check(f, call(f, s.owner.access(), null, Map.of("id", s.deviceId.toString())));
    }

    @Test
    void removeDeviceAlsoUsedInAnotherOwnersShop() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        client.login(other.phone, AuthClient.PIN, s.deviceId).statusCode(200);
        ObjectNode f = load("errors/device_in_other_shops.json");
        check(f, call(f, s.owner.access(), null, Map.of("id", s.deviceId.toString())));
    }

    // ---------------------------------------------------------------- shared phone

    /** A salesperson signed in on a shared phone, on its seller list with a PIN set by the owner. */
    StaffFixture sharedPhone() {
        StaffFixture s = StaffFixture.create(client);
        String base = "/v1/shops/" + s.owner.shopId + "/devices/" + s.deviceId;
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body(Map.of("shared", true))
                .post(base + "/shared").then().statusCode(204);
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body(Map.of("userId", s.userId))
                .post(base + "/sellers").then().statusCode(204);
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body(Map.of("pin", "4821"))
                .post(base + "/sellers/" + s.userId + "/pin").then().statusCode(204);
        return s;
    }

    Map<String, String> phoneParams(StaffFixture s) {
        return Map.of("shopId", s.owner.shopId.toString(), "deviceId", s.deviceId.toString(), "userId", s.userId);
    }

    @Test
    void sharedPhoneView() {
        StaffFixture s = sharedPhone();
        ObjectNode f = load("shared-phone.json");
        check(f, call(f, s.owner.access(), null, Map.of("shopId", s.owner.shopId.toString(),
                "deviceId", s.deviceId.toString())));
    }

    @Test
    void sharedPhoneSet() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("shared-phone-set.json");
        ObjectNode req = request(f, AuthApi.SharedSetting.class);
        check(f, call(f, s.owner.access(), req, Map.of("shopId", s.owner.shopId.toString(),
                "deviceId", s.deviceId.toString())));
    }

    @Test
    void sellerAdd() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("seller-add.json");
        ObjectNode req = request(f, AuthApi.NewSeller.class);
        req.put("userId", s.userId);
        check(f, call(f, s.owner.access(), req, Map.of("shopId", s.owner.shopId.toString(),
                "deviceId", s.deviceId.toString())));
    }

    @Test
    void sellerRemove() {
        StaffFixture s = sharedPhone();
        ObjectNode f = load("seller-remove.json");
        check(f, call(f, s.owner.access(), null, phoneParams(s)));
    }

    @Test
    void sellerPinSet() {
        StaffFixture s = sharedPhone();
        ObjectNode f = load("seller-pin-set.json");
        ObjectNode req = request(f, AuthApi.SellerPin.class);
        check(f, call(f, s.owner.access(), req, phoneParams(s)));
    }

    @Test
    void deviceSellers() {
        StaffFixture s = sharedPhone();
        ObjectNode f = load("device-sellers.json");
        check(f, call(f, s.access, null, Map.of("shopId", s.owner.shopId.toString())));
    }

    @Test
    void deviceSellerPin() {
        StaffFixture s = sharedPhone();
        ObjectNode f = load("device-seller-pin.json");
        ObjectNode req = request(f, AuthApi.ChangedSellerPin.class);
        req.put("shopId", s.owner.shopId.toString());
        req.put("baseVersion", phoneVersion(s));
        check(f, call(f, s.access, req, Map.of("userId", s.userId)));
    }

    /** A change started from a version the owner's reset has since replaced. */
    @Test
    void pinVersionConflict() {
        StaffFixture s = sharedPhone();
        int before = phoneVersion(s);
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body(Map.of("pin", "7305"))
                .post("/v1/shops/" + s.owner.shopId + "/devices/" + s.deviceId + "/sellers/" + s.userId + "/pin")
                .then().statusCode(204);
        ObjectNode f = load("errors/pin_version_conflict.json");
        ObjectNode req = request(f, AuthApi.ChangedSellerPin.class);
        req.put("shopId", s.owner.shopId.toString());
        req.put("baseVersion", before);
        check(f, call(f, s.access, req, Map.of("userId", s.userId)));
    }

    int phoneVersion(StaffFixture s) {
        return given().auth().oauth2(s.access).queryParam("shopId", s.owner.shopId.toString())
                .get("/v1/device/sellers").then().statusCode(200).extract().jsonPath().getInt("sellers[0].pinVersion");
    }

    @Test
    void notShared() {
        StaffFixture s = sharedPhone();
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body(Map.of("shared", false))
                .post("/v1/shops/" + s.owner.shopId + "/devices/" + s.deviceId + "/shared").then().statusCode(204);
        ObjectNode f = load("errors/not_shared.json");
        ObjectNode req = request(f, AuthApi.ChangedSellerPin.class);
        req.put("shopId", s.owner.shopId.toString());
        check(f, call(f, s.access, req, Map.of("userId", s.userId)));
    }

    @Test
    void version() {
        ObjectNode f = load("version.json");
        check(f, call(f, null, null, Map.of()));
    }

    @Test
    void health() {
        ObjectNode f = load("health.json");
        check(f, call(f, null, null, Map.of()));
    }

    // ---------------------------------------------------------------- errors the client must handle

    @Test
    void newPinSameAsTheTempPin() {
        AuthClient.Owner o = client.newOwner();
        String phone = AuthClient.newPhone();
        ReinstateStaffTest.add(o.access(), o.shopId, "Kofi", phone).statusCode(201);
        ObjectNode f = load("errors/invalid_newPin.json");
        ObjectNode req = request(f, AuthApi.ChangePin.class);
        req.put("phone", phone);
        req.put("pin", ReinstateStaffTest.AGAIN_PIN);
        req.put("newPin", ReinstateStaffTest.AGAIN_PIN);
        req.put("deviceId", UUID.randomUUID().toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void notInPlan() {
        AuthClient.Owner o = client.newOwner();
        com.storekeeper.api.access.TestPlans.give(PlansAuthTest.owner(o),
                com.storekeeper.api.access.TestPlans.allBut(com.storekeeper.api.access.Capability.MANAGE_SHOPS), "{}");
        ObjectNode f = load("errors/not_in_plan.json");
        ObjectNode req = request(f, AuthApi.NewShop.class);
        req.put("shopId", UUID.randomUUID().toString());
        check(f, call(f, o.access(), req, Map.of()));
    }

    @Test
    void limitReached() {
        AuthClient.Owner o = client.newOwner();
        com.storekeeper.api.access.TestPlans.give(PlansAuthTest.owner(o), "\"all\"", "{\"max_shops\": 1}");
        ObjectNode f = load("errors/limit_reached.json");
        ObjectNode req = request(f, AuthApi.NewShop.class);
        req.put("shopId", UUID.randomUUID().toString());
        check(f, call(f, o.access(), req, Map.of()));
    }

    @Test
    void invalidCredentials() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("errors/invalid_credentials.json");
        ObjectNode req = request(f, AuthApi.Login.class);
        req.put("phone", o.phone);
        req.put("pin", "111111");
        req.put("deviceId", o.deviceId.toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void locked() {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < AuthService.MAX_FAILED; i++) {
            client.login(o.phone, "111111", o.deviceId).statusCode(401);
        }
        ObjectNode f = load("errors/locked.json");
        ObjectNode req = request(f, AuthApi.Login.class);
        req.put("phone", o.phone);
        req.put("pin", AuthClient.PIN);
        req.put("deviceId", o.deviceId.toString());
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void rateLimited() {
        ObjectNode f = load("errors/too_many_attempts.json");
        ObjectNode req = request(f, AuthApi.Login.class);
        req.put("phone", AuthClient.newPhone());
        req.put("deviceId", UUID.randomUUID().toString());
        for (int i = 0; i < 10; i++) {
            call(f, null, req, Map.of());
        }
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void deviceRevoked() {
        StaffFixture s = StaffFixture.create(client);
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke").then().statusCode(200);
        ObjectNode f = load("errors/device_revoked.json");
        ObjectNode req = request(f, AuthApi.Login.class);
        req.put("phone", s.phone);
        req.put("pin", StaffFixture.NEW_PIN);
        req.put("deviceId", s.deviceId.toString());
        Response res = call(f, null, req, Map.of());
        check(f, res);
        assertEquals(f.at("/response/message").asText(), res.path("message"));
    }

    @Test
    void removedFromShop() {
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        ObjectNode f = load("errors/removed_from_shop.json");
        Response res = call(f, s.access, null, Map.of("shopId", s.owner.shopId.toString()));
        check(f, res);
        assertEquals(f.at("/response/message").asText(), res.path("message"));
    }

    @Test
    void movedShop() {
        StaffFixture s = StaffFixture.create(client);
        UUID second = UUID.randomUUID();
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", second.toString(), "shopName", "Kumasi Branch", "country", "GH"))
                .post("/v1/shops").then().statusCode(201);
        StaffEndpointsTest.move(s.owner.access(), s.owner.shopId, s.userId, second).statusCode(204);
        ObjectNode f = load("errors/moved_shop.json");
        Response res = call(f, s.access, null, Map.of("shopId", s.owner.shopId.toString()));
        check(f, res);
        assertEquals(f.at("/response/message").asText(), res.path("message"));
        assertEquals(second.toString(), res.path("toShopId"));
        assertEquals("Kumasi Branch", res.path("toShopName"));
    }

    @Test
    void refreshReused() {
        AuthClient.Owner o = client.newOwner();
        client.refresh(o.refresh()).statusCode(200);
        ObjectNode f = load("errors/refresh_reused.json");
        ObjectNode req = request(f, AuthApi.RefreshRequest.class);
        req.put("refreshToken", o.refresh());
        req.remove("deviceId"); // another device (or none): no grace window
        check(f, call(f, null, req, Map.of()));
    }

    @Test
    void shopNotRegistered() {
        UUID shop = UUID.randomUUID();
        ObjectNode f = load("errors/shop_not_registered.json");
        ObjectNode req = (ObjectNode) f.get("request").deepCopy();
        req.put("shopId", shop.toString());
        req.put("batchId", UUID.randomUUID().toString());
        String token = TestTokens.unregistered(UUID.randomUUID(), Role.OWNER, shop);
        check(f, call(f, token, req, Map.of()));
    }

    @Test
    void unauthorizedWithoutAToken() {
        ObjectNode f = load("errors/unauthorized.json");
        check(f, call(f, null, null, Map.of()));
    }

    @Test
    void unauthorizedWithATamperedOrIncompleteToken() {
        ObjectNode f = load("errors/unauthorized.json");
        String[] parts = TestTokens.owner(UUID.randomUUID()).split("\\.");
        String tampered = parts[0] + "." + parts[1] + "." + new StringBuilder(parts[2]).reverse();
        String badRole = TestTokens.withRawRole(UUID.randomUUID(), "admin", UUID.randomUUID());
        for (String token : java.util.List.of(tampered, badRole)) {
            Response res = given().auth().oauth2(token).get(f.get("path").asText());
            check(f, res);
            assertFalse(res.asString().contains(token), "the answer echoes the token");
        }
    }

    @Test
    void forbiddenForASalespersonOnAnOwnerEndpoint() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("errors/forbidden.json");
        check(f, call(f, s.access, null, Map.of()));
    }

    @Test
    void ownerOnlyForASalespersonRestorePush() {
        StaffFixture s = StaffFixture.create(client);
        ObjectNode f = load("errors/owner_only.json");
        ObjectNode req = (ObjectNode) f.get("request").deepCopy();
        req.put("shopId", s.owner.shopId.toString());
        req.put("deviceId", UUID.randomUUID().toString());
        req.put("batchId", UUID.randomUUID().toString());
        check(f, call(f, s.access, req, Map.of()));
    }

    @Test
    void forbiddenForAShopNotInTheToken() {
        AuthClient.Owner o = client.newOwner();
        ObjectNode f = load("errors/forbidden.json");
        check(f, given().auth().oauth2(o.access()).queryParam("shopId", UUID.randomUUID().toString())
                .get("/v1/sync/pull"));
        check(f, given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", AuthClient.newPhone(), "tempPin", "305718"))
                .post("/v1/shops/" + UUID.randomUUID() + "/staff"));
    }

    // ---------------------------------------------------------------- the viewer

    @Test
    void loginOfAViewer() {
        ViewerFixture v = ViewerFixture.create(client);
        ObjectNode f = load("login-viewer.json");
        Response res = call(f, null, viewerLogin(f, v), Map.of());
        check(f, res);
        assertEquals("viewer", res.path("role"));
        assertEquals(f.at("/response/capabilities").toString(),
                JSON.valueToTree(res.path("capabilities")).toString(), "the viewer's rights are the contract itself");
    }

    @Test
    void appUpdateRequired() {
        ViewerFixture v = ViewerFixture.create(client);
        ObjectNode f = load("errors/app_update_required.json");
        check(f, call(f, null, viewerLogin(f, v), Map.of()));
    }

    @Test
    void viewOnly() {
        ViewerFixture v = ViewerFixture.create(client);
        ObjectNode f = load("errors/view_only.json");
        ObjectNode req = (ObjectNode) f.get("request").deepCopy();
        req.put("shopId", v.owner.shopId.toString());
        req.put("deviceId", v.deviceId.toString());
        req.put("batchId", UUID.randomUUID().toString());
        check(f, call(f, v.access(), req, Map.of()));
    }

    @Test
    void people() {
        ViewerFixture v = ViewerFixture.create(client);
        PlansAuthTest.addStaff(v.owner, v.owner.shopId, AuthClient.newPhone()).statusCode(201);
        ObjectNode f = load("people.json");
        check(f, call(f, v.access(), null, Map.of("shopId", v.owner.shopId.toString())));
    }

    private static ObjectNode viewerLogin(ObjectNode fixture, ViewerFixture v) {
        ObjectNode req = request(fixture, AuthApi.Login.class);
        req.put("phone", v.phone);
        req.put("pin", ViewerFixture.PIN);
        req.put("deviceId", v.deviceId.toString());
        return req;
    }

    // ---------------------------------------------------------------- helpers

    static ObjectNode load(String name) {
        try (InputStream in = AuthContractTest.class.getClassLoader().getResourceAsStream("contract/auth/" + name)) {
            if (in == null) {
                throw new IllegalArgumentException("no fixture contract/auth/" + name);
            }
            return (ObjectNode) JSON.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A copy of the fixture request, after checking it names exactly the fields of {@code type}. */
    static ObjectNode request(ObjectNode fixture, Class<? extends Record> type) {
        ObjectNode req = (ObjectNode) fixture.get("request").deepCopy();
        Set<String> expected = new TreeSet<>(Arrays.stream(type.getRecordComponents())
                .map(RecordComponent::getName).toList());
        assertEquals(expected, names(req), "request fields of " + fixture.get("path").asText());
        return req;
    }

    Response call(ObjectNode fixture, String bearer, JsonNode body, Map<String, String> pathParams) {
        assertEquals(bearer != null, !fixture.get("bearer").isNull(), "bearer of " + fixture.get("path").asText());
        RequestSpecification r = client.req();
        if (bearer != null) {
            r = r.auth().oauth2(bearer);
        }
        if (body != null) {
            r = r.body(body.toString());
        }
        String path = fixture.get("path").asText();
        for (Map.Entry<String, String> p : pathParams.entrySet()) {
            path = path.replace("{" + p.getKey() + "}", p.getValue());
        }
        assertFalse(path.contains("{"), "unfilled path parameter in " + path);
        return r.request(fixture.get("method").asText(), path);
    }

    static void check(ObjectNode fixture, Response res) {
        String where = fixture.get("method").asText() + " " + fixture.get("path").asText();
        String body = res.asString();
        assertEquals(fixture.get("status").asInt(), res.statusCode(), where + " status; body " + body);
        JsonNode expected = fixture.get("response");
        if (expected.isNull()) {
            assertTrue(body == null || body.isEmpty(), where + " has a body: " + body);
            return;
        }
        try {
            JsonNode actual = JSON.readTree(body);
            sameShape(expected, actual, where);
            if (expected.has("error")) {
                // Error codes are the contract itself, so their values must match too.
                assertEquals(expected.get("error").asText(), actual.get("error").asText(), where + " error code");
            }
        } catch (IOException e) {
            fail(where + " answered no JSON: " + body);
        }
    }

    /** Same field names at every depth and the same JSON types; array items all match the fixture's first. */
    static void sameShape(JsonNode expected, JsonNode actual, String where) {
        assertEquals(type(expected), type(actual), where + " type; got " + actual);
        if (expected.isObject()) {
            assertEquals(names(expected), names(actual), where + " fields");
            expected.fieldNames().forEachRemaining(n -> sameShape(expected.get(n), actual.get(n), where + "." + n));
        } else if (expected.isArray() && !expected.isEmpty()) {
            assertFalse(actual.isEmpty(), where + " is empty, so its items cannot be checked");
            for (JsonNode item : actual) {
                sameShape(expected.get(0), item, where + "[]");
            }
        }
    }

    static String type(JsonNode n) {
        if (n.isIntegralNumber()) {
            return "integer";
        }
        return n.getNodeType() == JsonNodeType.NUMBER ? "decimal" : n.getNodeType().name().toLowerCase();
    }

    static Set<String> names(JsonNode n) {
        Set<String> out = new TreeSet<>();
        for (Iterator<String> it = n.fieldNames(); it.hasNext();) {
            out.add(it.next());
        }
        return out;
    }
}
