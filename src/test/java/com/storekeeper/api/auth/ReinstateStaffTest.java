package com.storekeeper.api.auth;

import static com.storekeeper.api.auth.StaffEndpointsTest.list;
import static com.storekeeper.api.auth.StaffEndpointsTest.pull;
import static com.storekeeper.api.auth.StaffEndpointsTest.remove;
import static com.storekeeper.api.auth.StaffEndpointsTest.staffPath;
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

/** Adding a removed salesperson again (owner decision, 4 Dec 2026). */
@QuarkusTest
class ReinstateStaffTest {

    static final String AGAIN_PIN = "592604";
    static final String LAST_PIN = "137946";

    final AuthClient client = new AuthClient();

    static ValidatableResponse add(String access, UUID shop, String name, String phone) {
        return given().auth().oauth2(access).contentType(ContentType.JSON)
                .body(Map.of("name", name, "phone", phone, "tempPin", AGAIN_PIN))
                .post(staffPath(shop)).then();
    }

    /** The owner's token after a new sign-in, which covers shops added since the last one. */
    String signInAgain(AuthClient.Owner o) {
        return client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200).extract().path("accessToken");
    }

    static void refused(String access, UUID shop, String phone) {
        add(access, shop, "Kofi", phone).statusCode(409).body("error", equalTo("phone_in_use"));
    }

    static String sale(UUID shop, UUID device, String actor) {
        return """
                {"deviceId":"%1$s","batchId":"%2$s","shopId":"%3$s","things":[],"events":[
                 {"id":"%4$s","shopId":"%3$s","deviceId":"%1$s","actorId":"%5$s","type":"transaction","v":1,
                  "createdAt":1796025600000,"payload":{"type":"sale","total_amount":500}}]}"""
                .formatted(device, UUID.randomUUID(), shop, UUID.randomUUID(), actor);
    }

    static ValidatableResponse push(String access, UUID shop, UUID device, String actor) {
        return given().auth().oauth2(access).contentType(ContentType.JSON).body(sale(shop, device, actor))
                .post("/v1/sync/push").then();
    }

    @Test
    void aRemovedSalespersonComesBackAsTheSameAccount() {
        StaffFixture s = StaffFixture.create(client);
        push(s.access, s.owner.shopId, s.deviceId, s.userId).statusCode(200).body("acceptedIds.size()", equalTo(1));
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);

        add(s.owner.access(), s.owner.shopId, "Kofi Mensah", s.phone).statusCode(201)
                .body("userId", equalTo(s.userId));
        list(s.owner.access(), s.owner.shopId).statusCode(200)
                .body("userId", contains((String) s.owner.session.get("userId"), s.userId))
                .body("[1].name", equalTo("Kofi Mensah"));

        client.refresh(s.refresh).statusCode(401);
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(401); // the old PIN is gone
        client.login(s.phone, AGAIN_PIN, s.deviceId).statusCode(403).body("error", equalTo("pin_change_required"));
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(200)
                .body("userId", equalTo(s.userId));
        String access = client.login(s.phone, LAST_PIN, s.deviceId).statusCode(200)
                .body("shopIds", contains(s.owner.shopId.toString()))
                .extract().path("accessToken");
        push(access, s.owner.shopId, s.deviceId, s.userId).statusCode(200)
                .body("acceptedIds.size()", equalTo(1))
                .body("rejected", empty());
        pull(s.owner.access(), s.owner.shopId).statusCode(200).body("events.actorId", contains(s.userId, s.userId));
    }

    @Test
    void theyMayComeBackToAnotherShopOfTheSameOwner() {
        StaffFixture s = StaffFixture.create(client);
        UUID second = new StaffEndpointsTest().secondShop(s);
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        add(signInAgain(s.owner), second, "Kofi", s.phone).statusCode(201).body("userId", equalTo(s.userId));
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(200)
                .body("shopIds", contains(second.toString()));
        list(s.owner.access(), s.owner.shopId).statusCode(200).body("role", contains("owner"));
    }

    @Test
    void onlyTheOwnerWhoRemovedThemMayAddThemAgain() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        refused(other.access(), other.shopId, s.phone);
        // The refusal changed nothing.
        client.login(s.phone, AGAIN_PIN, UUID.randomUUID()).statusCode(401);
        add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
    }

    @Test
    void ownersAndAssignedSalespersonsStayInUse() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        UUID second = new StaffEndpointsTest().secondShop(s);
        refused(s.owner.access(), s.owner.shopId, s.owner.phone);
        refused(s.owner.access(), s.owner.shopId, other.phone);
        refused(s.owner.access(), s.owner.shopId, s.phone);
        refused(signInAgain(s.owner), second, s.phone);
        // Added back once, they are assigned again.
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
        refused(s.owner.access(), s.owner.shopId, s.phone);
    }

    @Test
    void thePhoneTheRemovalBlockedWorksAgain() {
        StaffFixture s = StaffFixture.create(client);
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        client.login(s.owner.phone, AuthClient.PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked"));
        add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
        list(s.owner.access(), s.owner.shopId).statusCode(200)
                .body("[1].devices.id", contains(s.deviceId.toString()))
                .body("[1].devices[0].revokedAt", nullValue());
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(200);
    }

    @Test
    void aPhoneTheOwnerBlockedBeforeTheRemovalStaysBlocked() {
        MovableClock clock = MovableClock.install();
        StaffFixture s = StaffFixture.create(client);
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke").then().statusCode(200);
        clock.advance(java.time.Duration.ofSeconds(1));
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
        list(s.owner.access(), s.owner.shopId).statusCode(200).body("[1].devices[0].revokedAt", notNullValue());
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked"));
    }

    /** First blocked by the removal, then removed by the owner (the reason the remove endpoint writes). */
    @Test
    void aPhoneTheOwnerRemovedAfterTheStaffRemovalStaysBlocked() {
        StaffFixture s = StaffFixture.create(client);
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        setRevokedReason(s.deviceId, "owner_removed");
        add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked"));
        // On another phone they work again.
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, UUID.randomUUID()).statusCode(200);
    }

    static void setRevokedReason(UUID deviceId, String reason) {
        io.agroal.api.AgroalDataSource ds = io.quarkus.arc.Arc.container()
                .instance(io.agroal.api.AgroalDataSource.class).get();
        try (java.sql.Connection c = ds.getConnection();
                java.sql.PreparedStatement ps = c.prepareStatement(
                        "UPDATE device SET revoked_reason = ? WHERE id = ? AND revoked_at IS NOT NULL")) {
            ps.setString(1, reason);
            ps.setObject(2, deviceId);
            org.junit.jupiter.api.Assertions.assertEquals(1, ps.executeUpdate(), "the phone is not blocked");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
