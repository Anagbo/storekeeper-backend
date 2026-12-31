package com.storekeeper.api.auth;

import static com.storekeeper.api.auth.PlansAuthTest.addShop;
import static com.storekeeper.api.auth.PlansAuthTest.addStaff;
import static com.storekeeper.api.auth.PlansAuthTest.assertSession;
import static com.storekeeper.api.auth.PlansAuthTest.owner;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.storekeeper.api.access.TestPlans;
import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The free plan in session replies and limits, and the lapse of an owner's plan back to free. */
@QuarkusTest
class FreePlanAuthTest {

    /**
     * Every capability the role allows except view_reports, view_profit, set_costs, the two looks,
     * view_changes and manage_viewers.
     */
    static final List<String> FREE_OWNER = PlansAuthTest.ALL.stream()
            .filter(c -> !List.of("view_reports", "view_profit", "set_costs", "choose_palette", "choose_export_look",
                    "view_changes", "manage_viewers").contains(c)).toList();

    static final Map<String, Integer> FREE_LIMITS = Map.of("max_salespersons", 1, "max_shops", 1);

    final AuthClient client = new AuthClient();

    private Map<String, Object> refreshed(AuthClient.Owner o) {
        return client.refresh(o.refresh(), o.deviceId).statusCode(200).extract().jsonPath().getMap("");
    }

    @Test
    void aFreeOwnerAndSalespersonGetTheFreeCapabilitiesAndLimits() {
        StaffFixture s = StaffFixture.create(client);
        TestPlans.put(owner(s.owner), "free");
        assertSession(refreshed(s.owner), "owner", FREE_OWNER, FREE_LIMITS, "free");
        // A salesperson's role never had those; sell, debts and receiving stock stay.
        assertSession(client.refresh(s.refresh, s.deviceId).statusCode(200).extract().jsonPath().getMap(""),
                "salesperson", PlansAuthTest.SALESPERSON, FREE_LIMITS, "free");
    }

    /** The next refresh after a plan change carries the new plan's own list, for both roles and both ways. */
    @Test
    void thePlansOwnListFollowsAPlanChangeAtTheNextRefresh() {
        StaffFixture s = StaffFixture.create(client);
        Map<String, Object> ownerSession = s.owner.session;
        String staffRefresh = s.refresh;
        for (String plan : List.of("pilot", "free", "paid")) {
            TestPlans.put(owner(s.owner), plan);
            List<String> expected = plan.equals("free") ? FREE_OWNER : PlansAuthTest.ALL;
            ownerSession = client.refresh((String) ownerSession.get("refreshToken"), s.owner.deviceId)
                    .statusCode(200).extract().jsonPath().getMap("");
            assertEquals(expected, ownerSession.get("planCapabilities"), "owner on " + plan);
            Map<String, Object> staff = client.refresh(staffRefresh, s.deviceId).statusCode(200)
                    .extract().jsonPath().getMap("");
            staffRefresh = (String) staff.get("refreshToken");
            assertEquals(expected, staff.get("planCapabilities"), "salesperson on " + plan);
            assertEquals(PlansAuthTest.SALESPERSON, staff.get("capabilities"), "salesperson on " + plan);
        }
    }

    @Test
    void freeKeepsSellingDebtPaymentsAndStaffManagement() {
        AuthClient.Owner o = client.newOwner();
        TestPlans.put(owner(o), "free");
        List<String> caps = refreshedCaps(o);
        for (String never : List.of("sell", "take_debt_payment", "manage_staff", "record_expenses", "count_stock",
                "receive_stock", "invoices", "record_returns", "undo_returns")) {
            org.junit.jupiter.api.Assertions.assertTrue(caps.contains(never), never);
        }
    }

    @Test
    void freeRefusesASecondShopAndASecondSalesperson() {
        AuthClient.Owner o = client.newOwner();
        TestPlans.put(owner(o), "free");
        addStaff(o, o.shopId, AuthClient.newPhone()).statusCode(201);
        addStaff(o, o.shopId, AuthClient.newPhone()).statusCode(403).body("error", equalTo("limit_reached"));
        // One shop exists already.
        addShop(o).statusCode(403).body("error", equalTo("limit_reached"));
    }

    @Test
    void aSalespersonAboveTheFreeLimitIsKeptAndCanStillBeRemoved() {
        AuthClient.Owner o = client.newOwner();
        String first = AuthClient.newPhone();
        addStaff(o, o.shopId, first).statusCode(201);
        addStaff(o, o.shopId, AuthClient.newPhone()).statusCode(201);
        TestPlans.put(owner(o), "free");
        // The first can still set their PIN and sign in: the accounts are untouched.
        client.changePin(first, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, java.util.UUID.randomUUID())
                .statusCode(200);
        addStaff(o, o.shopId, AuthClient.newPhone()).statusCode(403).body("error", equalTo("limit_reached"));
        List<Map<String, Object>> staff = io.restassured.RestAssured.given().auth().oauth2(o.access())
                .get("/v1/shops/" + o.shopId + "/staff").then().statusCode(200).extract().jsonPath().getList("");
        List<Map<String, Object>> sellers = staff.stream().filter(m -> "salesperson".equals(m.get("role"))).toList();
        org.junit.jupiter.api.Assertions.assertEquals(2, sellers.size());
        StaffEndpointsTest.remove(o.access(), o.shopId, (String) sellers.get(0).get("userId")).statusCode(204);
    }

    @Test
    void anEndedPlanFallsBackToFreeAtOnce() {
        AuthClient.Owner o = client.newOwner();
        assertSession(refreshed(o), "owner", PlansAuthTest.ALL, Map.of(), "pilot");
        TestPlans.endsIn(owner(o), "-1 minute");
        assertSession(refreshed(o), "owner", FREE_OWNER, FREE_LIMITS, "free");
        addShop(o).statusCode(403).body("error", equalTo("limit_reached"));
        // A later end date, or none, is pilot again.
        TestPlans.endsIn(owner(o), "1 day");
        assertSession(refreshed(o), "owner", PlansAuthTest.ALL, Map.of(), "pilot");
        TestPlans.endsIn(owner(o), null);
        assertSession(refreshed(o), "owner", PlansAuthTest.ALL, Map.of(), "pilot");
    }

    @Test
    void anEndedPlanAlsoCoversTheSalespersonOfThatOwner() {
        StaffFixture s = StaffFixture.create(client);
        TestPlans.endsIn(owner(s.owner), "-1 second");
        assertSession(client.refresh(s.refresh, s.deviceId).statusCode(200).extract().jsonPath().getMap(""),
                "salesperson", PlansAuthTest.SALESPERSON, FREE_LIMITS, "free");
    }

    @SuppressWarnings("unchecked")
    private List<String> refreshedCaps(AuthClient.Owner o) {
        return (List<String>) refreshed(o).get("capabilities");
    }
}
