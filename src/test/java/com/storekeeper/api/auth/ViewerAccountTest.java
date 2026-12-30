package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Where the server decides by role: what a viewer's account counts as, for the owner and for support. */
@QuarkusTest
class ViewerAccountTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    @Test
    void aViewersSignInLivesAsLongAsAnOwners() {
        assertEquals(AuthService.Lifetime.of(Role.OWNER), AuthService.Lifetime.of(Role.VIEWER));
        assertEquals(Duration.ofDays(14), AuthService.Lifetime.of(Role.SALESPERSON).idle());
        assertEquals(Duration.ofDays(90), AuthService.Lifetime.of(Role.SALESPERSON).absolute());
        ViewerFixture v = ViewerFixture.create(client);
        long left = (long) v.session.get("refreshExpiresAt") - Instant.now().toEpochMilli();
        assertTrue(left > Duration.ofDays(29).toMillis() && left <= Duration.ofDays(30).toMillis(), left + " ms");
    }

    @Test
    void aViewerIsNotCountedAsASalespersonAndNotOnTheStaffList() {
        ViewerFixture v = ViewerFixture.create(client);
        TestPlans.give(PlansAuthTest.owner(v.owner), "\"all\"", "{\"max_salespersons\": 1}");
        String kofi = PlansAuthTest.addStaff(v.owner, v.owner.shopId, AuthClient.newPhone()).statusCode(201)
                .extract().path("userId");
        PlansAuthTest.addStaff(v.owner, v.owner.shopId, AuthClient.newPhone()).statusCode(403)
                .body("error", equalTo("limit_reached"));
        String owner = PlansAuthTest.owner(v.owner).toString();
        asOwner(v).get("/v1/shops/" + v.owner.shopId + "/staff").then().statusCode(200)
                .body("userId", equalTo(List.of(owner, kofi)))
                .body("role", equalTo(List.of("owner", "salesperson")));
    }

    /** The viewer signed in on the salesperson's shared phone too: listed with his role, never as a seller. */
    @Test
    void theDeviceListSaysViewerAndHeIsNeverASeller() {
        ViewerFixture v = ViewerFixture.create(client);
        String phone = AuthClient.newPhone();
        String kofi = PlansAuthTest.addStaff(v.owner, v.owner.shopId, phone).statusCode(201).extract().path("userId");
        UUID till = UUID.randomUUID();
        client.changePin(phone, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, till).statusCode(200);
        ViewerFixture.login(client, v.phone, ViewerFixture.PIN, till, ViewerFixture.KNOWN_ROLES).statusCode(200);

        String sellers = "/v1/shops/" + v.owner.shopId + "/devices/" + till + "/sellers";
        asOwner(v).body(Map.of("userId", kofi)).post(sellers).then().statusCode(204);
        asOwner(v).body(Map.of("userId", v.userId.toString())).post(sellers).then().statusCode(404);
        // A phone only the viewer signed in on is no phone of the shop to share.
        asOwner(v).body(Map.of("shared", true)).post("/v1/shops/" + v.owner.shopId + "/devices/" + v.deviceId + "/shared")
                .then().statusCode(404);

        String device = "find { it.id == '" + till + "' }";
        ValidatableResponse devices = asOwner(v).get("/v1/devices").then().statusCode(200)
                .body(device + ".sellerCount", equalTo(1))
                .body(device + ".users.role", containsInAnyOrder("viewer", "salesperson"))
                .body("find { it.id == '" + v.owner.deviceId + "' }.users.role", equalTo(List.of("owner")))
                .body("find { it.id == '" + v.deviceId + "' }.users.role", equalTo(List.of("viewer")));
        devices.body("id", hasItem(v.deviceId.toString()));
    }

    @Test
    void theOwnerCannotRemoveResetOrMoveAViewerYet() {
        ViewerFixture v = ViewerFixture.create(client);
        String path = "/v1/shops/" + v.owner.shopId + "/staff/" + v.userId;
        asOwner(v).post(path + "/remove").then().statusCode(404).body("error", equalTo("not_found"));
        asOwner(v).body(Map.of("tempPin", StaffFixture.TEMP_PIN)).post(path + "/reset-pin").then().statusCode(404)
                .body("error", equalTo("not_found"));
        asOwner(v).body(Map.of("toShopId", v.shop2.toString())).post(path + "/move").then().statusCode(404)
                .body("error", equalTo("not_found"));
        // His number is taken like any other, and he is still signed in.
        PlansAuthTest.addStaff(v.owner, v.owner.shopId, v.phone).statusCode(409).body("error", equalTo("phone_in_use"));
        client.refresh(v.refresh(), v.deviceId).statusCode(200).body("role", equalTo("viewer"));
    }

    @Test
    void aViewerHasNoRecoveryCodeAndSupportDoesNotResetHisPin() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        assertFalse(v.session.containsKey("needsRecoveryCode"));
        client.recover(v.phone, (String) v.owner.session.get("recoveryCode"), ViewerFixture.NEW_PIN, v.deviceId)
                .statusCode(401).body("error", equalTo("invalid_credentials"));
        try (Connection c = database.getConnection()) {
            String said = assertThrows(SupportReset.Refused.class, () -> SupportReset.find(c, v.phone)).getMessage();
            assertTrue(said.contains("view-only owner"), said);
            assertEquals(v.owner.phone.substring(v.owner.phone.length() - 3),
                    SupportReset.find(c, v.owner.phone).lastDigits(), "the running owner as before");
        } catch (SupportReset.Refused e) {
            throw new AssertionError(e);
        }
    }

    private static io.restassured.specification.RequestSpecification asOwner(ViewerFixture v) {
        return given().auth().oauth2(v.ownerAccess).contentType(ContentType.JSON);
    }
}
