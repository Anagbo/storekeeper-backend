package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.storekeeper.api.access.TestPlans;
import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The viewer ("Owner (view only)") at sign-in: the role's name everywhere it is written, and both shops. */
@QuarkusTest
class ViewerSignInTest {

    final AuthClient client = new AuthClient();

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
