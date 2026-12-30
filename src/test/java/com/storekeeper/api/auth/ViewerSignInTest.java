package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.storekeeper.api.access.TestPlans;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The viewer ("Owner (view only)") at sign-in: the role's name everywhere it is written, and both shops. */
@QuarkusTest
class ViewerSignInTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    @Test
    void theSessionTheTokenAndARefreshSayViewerForEveryShop() {
        ViewerFixture v = ViewerFixture.create(client);
        String shop1 = v.owner.shopId.toString();
        ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES)
                .statusCode(200)
                .body("role", equalTo("viewer"))
                .body("userId", equalTo(v.userId.toString()))
                .body("shopIds", containsInAnyOrder(shop1, v.shop2.toString()))
                .body("shops.role", everyItem(equalTo("viewer")))
                .body("needsRecoveryCode", nullValue())
                .body("recoveryCode", nullValue());
        client.refresh(v.refresh(), v.deviceId).statusCode(200)
                .body("role", equalTo("viewer"))
                .body("shopIds", containsInAnyOrder(shop1, v.shop2.toString()));
        for (String shop : List.of(shop1, v.shop2.toString())) {
            given().auth().oauth2(v.access()).get("/test/access/" + shop).then().statusCode(200)
                    .body("role", equalTo("viewer"));
        }
        given().auth().oauth2(v.access()).get("/test/access/" + UUID.randomUUID()).then().statusCode(403);
    }

    /** The plan is the shop's owner's: the same list and limits as the owner's reply, the rights role AND plan. */
    @Test
    void theRightsOnEachPlan() {
        ViewerFixture v = ViewerFixture.create(client);
        List<String> onFree = PlansAuthTest.VIEWER.stream()
                .filter(c -> !List.of("view_reports", "view_profit", "view_changes").contains(c)).toList();
        String refresh = v.refresh();
        for (String plan : List.of("pilot", "paid", "free")) {
            TestPlans.put(PlansAuthTest.owner(v.owner), plan);
            boolean free = plan.equals("free");
            Map<String, Object> session = client.refresh(refresh, v.deviceId).statusCode(200)
                    .extract().jsonPath().getMap("");
            refresh = (String) session.get("refreshToken");
            PlansAuthTest.assertSession(session, "viewer", free ? onFree : PlansAuthTest.VIEWER,
                    free ? FreePlanAuthTest.FREE_LIMITS : Map.of(), plan);
            assertEquals(free ? FreePlanAuthTest.FREE_OWNER : PlansAuthTest.ALL, session.get("planCapabilities"), plan);
        }
    }

    /** An app that does not name the role in knownRoles is told to update: after the PIN, and nothing is kept. */
    @Test
    void anAppThatDoesNotKnowTheRoleMustBeUpdated() throws SQLException {
        AuthClient.Owner owner = client.newOwner();
        String phone = AuthClient.newPhone();
        UUID device = UUID.randomUUID();
        UUID viewer = ViewerFixture.insert(phone, false, owner.shopId);
        for (List<String> known : Arrays.asList(null, List.<String>of(), List.of("owner", "salesperson", "Viewer", "boss"))) {
            ViewerFixture.login(client, phone, ViewerFixture.PIN, device, known).statusCode(403)
                    .body("error", equalTo("app_update_required")).body("size()", equalTo(1));
            ViewerFixture.changePin(client, phone, ViewerFixture.PIN, ViewerFixture.NEW_PIN, device, known)
                    .statusCode(403).body("error", equalTo("app_update_required"));
        }
        // A wrong PIN says nothing about the account, with or without the field.
        ViewerFixture.login(client, phone, "111999", device, null).statusCode(401)
                .body("error", equalTo("invalid_credentials")).body("size()", equalTo(1));
        assertEquals("1", count("SELECT failed_attempts FROM app_user WHERE id = ?", viewer), "only the wrong PIN counts");
        ViewerFixture.login(client, phone, ViewerFixture.PIN, device, null).statusCode(403);
        assertEquals("0", count("SELECT count(*) FROM refresh_token WHERE user_id = ?", viewer), "no session");
        assertEquals("0", count("SELECT count(*) FROM device WHERE id = ?", device), "no phone");
        assertEquals("1", count("SELECT count(*) FROM auth_audit WHERE user_id = ?", viewer), "only the wrong PIN");

        // The PIN is still the old one; an unknown name next to viewer is ignored.
        ViewerFixture.login(client, phone, ViewerFixture.PIN, device, List.of("boss", "viewer")).statusCode(200)
                .body("role", equalTo("viewer"));
    }

    @Test
    void theUpdateComesBeforeThePinChangeAndNobodyElseIsAsked() {
        AuthClient.Owner owner = client.newOwner();
        String phone = AuthClient.newPhone();
        ViewerFixture.insert(phone, true, owner.shopId);
        ViewerFixture.login(client, phone, ViewerFixture.PIN, UUID.randomUUID(), null).statusCode(403)
                .body("error", equalTo("app_update_required"));
        for (List<String> known : Arrays.asList(null, List.of("boss"))) {
            ViewerFixture.login(client, owner.phone, AuthClient.PIN, owner.deviceId, known).statusCode(200)
                    .body("role", equalTo("owner"));
        }
    }

    private String count(String sql, UUID id) throws SQLException {
        try (Connection c = database.getConnection()) {
            return Sql.one(c, sql, rs -> rs.getString(1), id);
        }
    }

    @Test
    void aTempPinAnswersWithTheRoleAndTheOwnPinSignsIn() {
        AuthClient.Owner owner = client.newOwner();
        String phone = AuthClient.newPhone();
        UUID device = UUID.randomUUID();
        ViewerFixture.insert(phone, true, owner.shopId);
        ViewerFixture.login(client, phone, ViewerFixture.PIN, device, ViewerFixture.KNOWN_ROLES).statusCode(403)
                .body("error", equalTo("pin_change_required")).body("role", equalTo("viewer"));
        ViewerFixture.changePin(client, phone, ViewerFixture.PIN, ViewerFixture.NEW_PIN, device,
                ViewerFixture.KNOWN_ROLES).statusCode(200)
                .body("role", equalTo("viewer")).body("recoveryCode", nullValue());
    }
}
