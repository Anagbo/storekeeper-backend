package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.TestPlans;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Session replies carry capabilities, limits and planId; staff and shop adds respect the plan. */
@QuarkusTest
class PlansAuthTest {

    static final List<String> ALL = List.of("sell", "take_debt_payment", "view_today", "view_today_spent", "view_owed",
            "manage_customers", "delete_records", "add_manual_debt", "correct_debts", "view_items", "edit_items",
            "set_costs", "receive_stock", "count_stock", "record_expenses", "view_suppliers", "view_reports",
            "view_profit", "manage_staff", "manage_shops", "change_shop_settings", "acknowledge_attention",
            "choose_palette", "choose_export_look", "invoices", "manage_price_levels", "change_sale_price_level",
            "view_all_shops", "view_changes", "manage_viewers", "upload_stock", "record_returns", "undo_returns");

    static final List<String> SALESPERSON = List.of("sell", "take_debt_payment", "view_today", "view_owed",
            "manage_customers", "view_items", "receive_stock", "invoices", "record_returns");

    static final List<String> VIEWER = List.of("view_today", "view_today_spent", "view_owed", "view_items",
            "view_suppliers", "view_reports", "view_profit", "view_all_shops", "view_changes");

    static final List<String> LOOKS = List.of("choose_palette", "choose_export_look");

    final AuthClient client = new AuthClient();

    // ---- session replies

    @Test
    void pilotRepliesCarryTheRoleCapabilitiesNoLimitsAndPilot() {
        StaffFixture s = StaffFixture.create(client);
        assertSession(s.owner.session, "owner", ALL, Map.of(), "pilot");
        Map<String, Object> staff = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200)
                .extract().jsonPath().getMap("");
        assertSession(staff, "salesperson", SALESPERSON, Map.of(), "pilot");
        assertSession(client.refresh(s.owner.refresh(), s.owner.deviceId).statusCode(200).extract().jsonPath()
                .getMap(""), "owner", ALL, Map.of(), "pilot");
        assertSession(client.recover(s.owner.phone, (String) s.owner.session.get("recoveryCode"), "551234",
                UUID.randomUUID()).statusCode(200).extract().jsonPath().getMap(""), "owner", ALL, Map.of(), "pilot");
    }

    @Test
    void repliesFollowTheOwnersPlanForOwnerAndSalesperson() {
        StaffFixture s = StaffFixture.create(client);
        String plan = TestPlans.give(owner(s.owner), "[\"view_reports\", \"view_today\"]",
                "{\"max_shops\": 1, \"max_salespersons\": 3}");
        Map<String, Object> owner = client.refresh(s.owner.refresh(), s.owner.deviceId).statusCode(200)
                .extract().jsonPath().getMap("");
        assertSession(owner, "owner", List.of("sell", "take_debt_payment", "view_today", "view_reports", "manage_staff"),
                Map.of("max_salespersons", 3, "max_shops", 1), plan);
        assertSession(client.refresh(s.refresh, s.deviceId).statusCode(200).extract().jsonPath().getMap(""),
                "salesperson", List.of("sell", "take_debt_payment", "view_today"),
                Map.of("max_salespersons", 3, "max_shops", 1), plan);
    }

    /** The seeded plans as the database holds them: pilot and paid allow both looks, free neither. */
    @Test
    void paidAndPilotAllowTheTwoLooksAndFreeNeither() {
        AuthClient.Owner o = client.newOwner();
        for (String plan : List.of("paid", "pilot", "free")) {
            TestPlans.put(owner(o), plan);
            Map<String, Object> session = client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200)
                    .extract().jsonPath().getMap("");
            assertEquals(plan, session.get("planId"));
            List<?> capabilities = (List<?>) session.get("capabilities");
            for (String look : LOOKS) {
                assertEquals(!plan.equals("free"), capabilities.contains(look), plan + " " + look);
            }
        }
    }

    /** Owner decision, 25 Dec 2026: invoices is for both roles on every seeded plan, free included. */
    @Test
    void everyPlanAllowsInvoicesForOwnerAndSalesperson() {
        StaffFixture s = StaffFixture.create(client);
        for (String plan : List.of("paid", "pilot", "free")) {
            TestPlans.put(owner(s.owner), plan);
            for (Map<String, Object> session : List.<Map<String, Object>>of(
                    client.login(s.owner.phone, AuthClient.PIN, s.owner.deviceId).statusCode(200)
                            .extract().jsonPath().getMap(""),
                    client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200)
                            .extract().jsonPath().getMap(""))) {
                assertEquals(plan, session.get("planId"));
                for (String list : List.of("capabilities", "planCapabilities")) {
                    assertEquals(true, ((List<?>) session.get(list)).contains("invoices"),
                            plan + " " + session.get("role") + " " + list);
                }
            }
        }
    }

    /** Owner decision, 27 Dec 2026: every plan allows price levels; the owner has both names, a salesperson neither. */
    @Test
    void everyPlanAllowsPriceLevelsForTheOwnerOnly() {
        StaffFixture s = StaffFixture.create(client);
        for (String plan : List.of("paid", "pilot", "free")) {
            TestPlans.put(owner(s.owner), plan);
            Map<String, Object> owner = client.login(s.owner.phone, AuthClient.PIN, s.owner.deviceId).statusCode(200)
                    .extract().jsonPath().getMap("");
            Map<String, Object> staff = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200)
                    .extract().jsonPath().getMap("");
            for (String name : List.of("manage_price_levels", "change_sale_price_level")) {
                assertEquals(true, ((List<?>) owner.get("capabilities")).contains(name), plan + " owner " + name);
                assertEquals(false, ((List<?>) staff.get("capabilities")).contains(name), plan + " staff " + name);
                assertEquals(true, ((List<?>) staff.get("planCapabilities")).contains(name), plan + " plan " + name);
            }
        }
    }

    /** planCapabilities is the owner's plan before the role: the same list for the owner and a salesperson. */
    @Test
    void everySessionReplyCarriesThePlansOwnListForEveryRole() {
        StaffFixture s = StaffFixture.create(client);
        Map<String, Object> staff = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200)
                .extract().jsonPath().getMap("");
        assertEquals(ALL, staff.get("planCapabilities"), "salesperson login");
        assertEquals(SALESPERSON, staff.get("capabilities"), "role AND plan, as before: neither look");
        assertEquals(ALL, client.refresh(s.refresh, s.deviceId).statusCode(200).extract().path("planCapabilities"),
                "salesperson refresh");
        assertEquals(ALL, s.owner.session.get("planCapabilities"), "register-shop");
        assertEquals(ALL, client.login(s.owner.phone, AuthClient.PIN, s.owner.deviceId).statusCode(200)
                .extract().path("planCapabilities"), "owner login");
        assertEquals(ALL, client.refresh(s.owner.refresh(), s.owner.deviceId).statusCode(200)
                .extract().path("planCapabilities"), "owner refresh");
        assertEquals(ALL, client.recover(s.owner.phone, (String) s.owner.session.get("recoveryCode"), "551234",
                UUID.randomUUID()).statusCode(200).extract().path("planCapabilities"), "recover-owner-pin");
    }

    /** A refresh as older phones send it (no deviceId) still works and still carries role. */
    @Test
    void anOldStyleRequestStillWorks() {
        AuthClient.Owner o = client.newOwner();
        assertSession(client.refresh(o.refresh()).statusCode(200).extract().jsonPath().getMap(""), "owner", ALL,
                Map.of(), "pilot");
    }

    // ---- max_shops

    @Test
    void maxShopsRefusesTheShopAboveIt() {
        AuthClient.Owner o = client.newOwner();
        TestPlans.give(owner(o), "\"all\"", "{\"max_shops\": 2}");
        addShop(o).statusCode(201);
        addShop(o).statusCode(403).body("error", org.hamcrest.Matchers.equalTo("limit_reached"));
    }

    @Test
    void addAShopNeedsManageShops() {
        AuthClient.Owner o = client.newOwner();
        TestPlans.give(owner(o), TestPlans.allBut(Capability.MANAGE_SHOPS), "{}");
        addShop(o).statusCode(403).body("error", org.hamcrest.Matchers.equalTo("not_in_plan"));
    }

    @Test
    void aSalespersonStillGetsTheRoleRefusalFirst() {
        StaffFixture s = StaffFixture.create(client);
        TestPlans.give(owner(s.owner), "[]", "{\"max_shops\": 0}");
        given().auth().oauth2(s.access).contentType(ContentType.JSON)
                .body(Map.of("shopId", UUID.randomUUID().toString(), "shopName", "Second", "country", "GH"))
                .post("/v1/shops").then().statusCode(403).body("error", org.hamcrest.Matchers.equalTo("forbidden"));
    }

    // ---- max_salespersons

    @Test
    void maxSalespersonsCountsAcrossAllTheOwnersShops() {
        AuthClient.Owner o = client.newOwner();
        Map<String, Object> added = addShop(o).statusCode(201).extract().jsonPath().getMap("");
        o.session.put("accessToken", added.get("accessToken")); // covers the new shop too
        UUID second = UUID.fromString((String) added.get("shopId"));
        TestPlans.give(owner(o), "\"all\"", "{\"max_salespersons\": 1}");
        addStaff(o, second, AuthClient.newPhone()).statusCode(201);
        addStaff(o, o.shopId, AuthClient.newPhone()).statusCode(403)
                .body("error", org.hamcrest.Matchers.equalTo("limit_reached"));
        addStaff(o, second, AuthClient.newPhone()).statusCode(403)
                .body("error", org.hamcrest.Matchers.equalTo("limit_reached"));
    }

    @Test
    void maxSalespersonsAlsoRefusesAddingSomeoneAgain() {
        StaffFixture s = StaffFixture.create(client);
        TestPlans.give(owner(s.owner), "\"all\"", "{\"max_salespersons\": 1}");
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        addStaff(s.owner, s.owner.shopId, AuthClient.newPhone()).statusCode(201);
        addStaff(s.owner, s.owner.shopId, s.phone).statusCode(403)
                .body("error", org.hamcrest.Matchers.equalTo("limit_reached"));
    }

    @Test
    void manageStaffIsNeverRemovedSoOnlyTheLimitStopsAddingAndRemovingNeverDoes() {
        StaffFixture s = StaffFixture.create(client);
        TestPlans.give(owner(s.owner), "[]", "{\"max_salespersons\": 0}");
        addStaff(s.owner, s.owner.shopId, AuthClient.newPhone()).statusCode(403)
                .body("error", org.hamcrest.Matchers.equalTo("limit_reached"));
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
    }

    @Test
    void pilotHasNoLimits() {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 3; i++) {
            addShop(o).statusCode(201);
            addStaff(o, o.shopId, AuthClient.newPhone()).statusCode(201);
        }
    }

    // ---- helpers

    static UUID owner(AuthClient.Owner o) {
        return UUID.fromString((String) o.session.get("userId"));
    }

    static ValidatableResponse addShop(AuthClient.Owner o) {
        return given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", UUID.randomUUID().toString(), "shopName", "Another", "country", "GH"))
                .post("/v1/shops").then();
    }

    static ValidatableResponse addStaff(AuthClient.Owner o, UUID shop, String phone) {
        return given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", phone, "tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + shop + "/staff").then();
    }

    static void assertSession(Map<String, Object> session, String role, List<String> capabilities,
            Map<String, Integer> limits, String planId) {
        assertEquals(role, session.get("role"), "role is kept for older phones");
        assertEquals(capabilities, session.get("capabilities"));
        assertEquals(limits, session.get("limits"));
        assertEquals(planId, session.get("planId"));
    }
}
