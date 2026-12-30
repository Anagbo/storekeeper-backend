package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.storekeeper.api.access.TestPlans;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The owner's calls for viewers: add, list, the profit switch and a new temp PIN, and who may make them. */
@QuarkusTest
class ViewersTest {

    static final List<String> BY_ID = List.of("/sees-profit", "/reset-pin", "/remove");

    final AuthClient client = new AuthClient();

    @Test
    void anAddedViewerChoosesHisPinAndSeesEveryShop() {
        ViewerFixture v = ViewerFixture.create(client);
        String phone = AuthClient.newPhone();
        UUID device = UUID.randomUUID();
        long before = Instant.now().toEpochMilli();
        String id = add(v.ownerAccess, "Kwame", phone, false).statusCode(201).body("size()", equalTo(1))
                .extract().path("userId");

        JsonPath row = row(v.ownerAccess, id);
        assertEquals("Kwame", row.getString("name"));
        assertEquals(phone, row.getString("phone"));
        assertEquals(false, row.getBoolean("seesProfit"));
        assertTrue(row.getLong("addedAt") >= before && row.getLong("addedAt") <= Instant.now().toEpochMilli());
        assertNull(row.get("lastSeenAt"), "never signed in");

        ViewerFixture.login(client, phone, StaffFixture.TEMP_PIN, device, ViewerFixture.KNOWN_ROLES).statusCode(403)
                .body("error", equalTo("pin_change_required")).body("role", equalTo("viewer"));
        ViewerFixture.changePin(client, phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN, device,
                ViewerFixture.KNOWN_ROLES).statusCode(200)
                .body("userId", equalTo(id)).body("name", equalTo("Kwame")).body("role", equalTo("viewer"))
                .body("shopIds", containsInAnyOrder(v.owner.shopId.toString(), v.shop2.toString()));
        assertTrue(row(v.ownerAccess, id).getLong("lastSeenAt") >= before);
        // The other one is on the list too, and sees profit from the start.
        assertEquals(true, row(v.ownerAccess, v.userId.toString()).getBoolean("seesProfit"));
    }

    @Test
    void whatIsMissingOrTakenIsRefusedAsForASalesperson() {
        ViewerFixture v = ViewerFixture.create(client);
        String staff = AuthClient.newPhone();
        PlansAuthTest.addStaff(v.owner, v.owner.shopId, staff).statusCode(201);
        for (String taken : List.of(v.owner.phone, staff, v.phone)) {
            add(v.ownerAccess, "Kwame", taken, true).statusCode(409).body("error", equalTo("phone_in_use"));
        }
        add(v.ownerAccess, " ", AuthClient.newPhone(), true).statusCode(400).body("error", equalTo("invalid_name"));
        add(v.ownerAccess, "Kwame", "12", true).statusCode(400).body("error", equalTo("invalid_phone"));
        owner(v.ownerAccess).body(Map.of("name", "Kwame", "phone", AuthClient.newPhone(), "tempPin", "12"))
                .post("/v1/viewers").then().statusCode(400).body("error", equalTo("invalid_tempPin"));
        owner(v.ownerAccess).body("{}").post("/v1/viewers/" + v.userId + "/sees-profit").then().statusCode(400)
                .body("error", equalTo("invalid_seesProfit"));
        for (String call : BY_ID) {
            call(v.ownerAccess, "nobody", call).statusCode(400).body("error", equalTo("invalid_viewerId"));
        }
        assertEquals(1, list(v.ownerAccess).size());
    }

    @Test
    void onlyTheOwnerOfThisViewerMayCall() {
        ViewerFixture v = ViewerFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        StaffFixture staff = StaffFixture.create(client);
        String id = v.userId.toString();

        add(staff.access, "Kwame", AuthClient.newPhone(), true).statusCode(403).body("error", equalTo("forbidden"));
        owner(staff.access).get("/v1/viewers").then().statusCode(403).body("error", equalTo("forbidden"));
        add(v.access(), "Kwame", AuthClient.newPhone(), true).statusCode(403).body("error", equalTo("view_only"));
        owner(v.access()).get("/v1/viewers").then().statusCode(403).body("error", equalTo("forbidden"));
        given().get("/v1/viewers").then().statusCode(401);
        for (String call : BY_ID) {
            call(staff.access, id, call).statusCode(403).body("error", equalTo("forbidden"));
            call(v.access(), id, call).statusCode(403).body("error", equalTo("view_only"));
            // Another owner's viewer, a salesperson and nobody at all look the same.
            call(other.access(), id, call).statusCode(404).body("error", equalTo("not_found"));
            call(staff.owner.access(), staff.userId, call).statusCode(404).body("error", equalTo("not_found"));
            call(v.ownerAccess, UUID.randomUUID().toString(), call).statusCode(404).body("error", equalTo("not_found"));
        }
        assertEquals(List.of(), list(other.access()));
        client.refresh(v.refresh(), v.deviceId).statusCode(200); // nothing happened to him
        assertEquals(true, row(v.ownerAccess, id).getBoolean("seesProfit"));
    }

    @Test
    void fiveAtMostAndNeverCountedAsSalespersons() {
        AuthClient.Owner o = client.newOwner();
        TestPlans.give(PlansAuthTest.owner(o), "\"all\"", "{\"max_salespersons\": 1}");
        String first = null;
        for (int i = 0; i < Viewers.MAX_VIEWERS; i++) {
            String id = add(o.access(), "V" + i, AuthClient.newPhone(), true).statusCode(201).extract().path("userId");
            first = first == null ? id : first;
        }
        assertEquals(5, Viewers.MAX_VIEWERS, "the number is decided");
        PlansAuthTest.addStaff(o, o.shopId, AuthClient.newPhone()).statusCode(201);
        add(o.access(), "Sixth", AuthClient.newPhone(), true).statusCode(403).body("error", equalTo("limit_reached"));
        call(o.access(), first, "/remove").statusCode(204);
        add(o.access(), "Sixth", AuthClient.newPhone(), true).statusCode(201);
    }

    @Test
    void addingIsRateLimitedPerOwner() {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 30; i++) {
            add(o.access(), " ", AuthClient.newPhone(), true).statusCode(400);
        }
        add(o.access(), "Kwame", AuthClient.newPhone(), true).statusCode(429)
                .body("error", equalTo("too_many_attempts"));
        add(client.newOwner().access(), "Kwame", AuthClient.newPhone(), true).statusCode(201);
    }

    /** The free plan has no manage_viewers: nothing new, but he still signs in and can be taken off. */
    @Test
    void onTheFreePlanAViewerStaysAndCanBeRemoved() {
        ViewerFixture v = ViewerFixture.create(client);
        TestPlans.put(PlansAuthTest.owner(v.owner), "free");
        String id = v.userId.toString();
        add(v.ownerAccess, "Kwame", AuthClient.newPhone(), true).statusCode(403).body("error", equalTo("not_in_plan"));
        owner(v.ownerAccess).get("/v1/viewers").then().statusCode(403).body("error", equalTo("not_in_plan"));
        call(v.ownerAccess, id, "/sees-profit").statusCode(403).body("error", equalTo("not_in_plan"));
        call(v.ownerAccess, id, "/reset-pin").statusCode(403).body("error", equalTo("not_in_plan"));
        ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES).statusCode(200);
        call(v.ownerAccess, id, "/remove").statusCode(204);
        ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES).statusCode(403)
                .body("error", equalTo("removed_from_shop"));
    }

    @Test
    void aNewTempPinEndsHisSignInsAndMustBeChanged() {
        ViewerFixture v = ViewerFixture.create(client);
        call(v.ownerAccess, v.userId.toString(), "/reset-pin").statusCode(204);
        client.refresh(v.refresh(), v.deviceId).statusCode(401).body("error", equalTo("invalid_refresh"));
        ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES).statusCode(401);
        ViewerFixture.login(client, v.phone, StaffFixture.TEMP_PIN, v.deviceId, ViewerFixture.KNOWN_ROLES)
                .statusCode(403).body("error", equalTo("pin_change_required"));
        ViewerFixture.changePin(client, v.phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN, v.deviceId,
                ViewerFixture.KNOWN_ROLES).statusCode(200);
    }

    @Test
    void theSwitchIsOnTheList() {
        ViewerFixture v = ViewerFixture.create(client);
        String id = v.userId.toString();
        for (boolean on : new boolean[] {false, false, true, true}) {
            setSeesProfit(v.ownerAccess, id, on).statusCode(204);
            assertEquals(on, row(v.ownerAccess, id).getBoolean("seesProfit"));
        }
    }

    @Test
    void viewProfitGoesAndComesWithTheSwitchAtTheNextRefresh() {
        ViewerFixture v = ViewerFixture.create(client);
        List<String> without = PlansAuthTest.VIEWER.stream().filter(c -> !c.equals("view_profit")).toList();
        String refresh = v.refresh();
        for (boolean on : new boolean[] {false, true}) {
            setSeesProfit(v.ownerAccess, v.userId.toString(), on).statusCode(204);
            refresh = client.refresh(refresh, v.deviceId).statusCode(200)
                    .body("capabilities", equalTo(on ? PlansAuthTest.VIEWER : without))
                    .body("planCapabilities", equalTo(PlansAuthTest.ALL)) // the plan is the owner's, not his switch
                    .extract().path("refreshToken");
        }
        setSeesProfit(v.ownerAccess, v.userId.toString(), false).statusCode(204);
        ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES).statusCode(200)
                .body("capabilities", equalTo(without));
        client.login(v.owner.phone, AuthClient.PIN, v.owner.deviceId).statusCode(200)
                .body("capabilities", equalTo(PlansAuthTest.ALL));
    }

    /** Off and on again between two refreshes leaves the rights as they were; the time still tells it. */
    @Test
    void profitSwitchAtMovesWithEveryRealSwitchOnly() {
        ViewerFixture v = ViewerFixture.create(client);
        String id = v.userId.toString();
        long added = row(v.ownerAccess, id).getLong("addedAt");
        assertEquals(added, v.session.get("profitSwitchAt"), "never switched: the time he was added");

        setSeesProfit(v.ownerAccess, id, true).statusCode(204); // on already
        ValidatableResponse reply = client.refresh(v.refresh(), v.deviceId).statusCode(200)
                .body("profitSwitchAt", equalTo(added));

        long last = added;
        for (boolean on : new boolean[] {false, true}) {
            setSeesProfit(v.ownerAccess, id, on).statusCode(204);
            reply = client.refresh(reply.extract().path("refreshToken"), v.deviceId).statusCode(200);
            long switched = reply.extract().<Long>path("profitSwitchAt");
            assertTrue(switched > last, "moved at " + on);
            assertEquals(owner(v.access()).get("/v1/viewer-events").then().extract().<Long>path("[0].at"), switched);
            last = switched;
            setSeesProfit(v.ownerAccess, id, on).statusCode(204); // the same value again
            reply = client.refresh(reply.extract().path("refreshToken"), v.deviceId).statusCode(200)
                    .body("profitSwitchAt", equalTo(last));
        }

        // Off and on between two refreshes: the same rights as before, and another time.
        Object rights = reply.extract().path("capabilities");
        setSeesProfit(v.ownerAccess, id, false).statusCode(204);
        setSeesProfit(v.ownerAccess, id, true).statusCode(204);
        reply = client.refresh(reply.extract().path("refreshToken"), v.deviceId).statusCode(200)
                .body("capabilities", equalTo(rights));
        long both = reply.extract().<Long>path("profitSwitchAt");
        assertTrue(both > last);
        ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES).statusCode(200)
                .body("profitSwitchAt", equalTo(both));
    }

    @Test
    void profitSwitchAtIsInEverySessionReplyOfAViewerAndOfNobodyElse() {
        ViewerFixture v = ViewerFixture.create(client);
        String phone = AuthClient.newPhone();
        UUID device = UUID.randomUUID();
        String id = add(v.ownerAccess, "Kwame", phone, false).statusCode(201).extract().path("userId");
        long added = row(v.ownerAccess, id).getLong("addedAt");
        String code = ViewerFixture.changePin(client, phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN, device,
                ViewerFixture.KNOWN_ROLES).statusCode(200).body("profitSwitchAt", equalTo(added))
                .extract().path("recoveryCode");
        ViewerFixture.recover(client, phone, code, ViewerFixture.PIN, device, ViewerFixture.KNOWN_ROLES)
                .statusCode(200).body("profitSwitchAt", equalTo(added));

        // Added again: from then on, whatever was switched before.
        setSeesProfit(v.ownerAccess, id, true).statusCode(204);
        call(v.ownerAccess, id, "/remove").statusCode(204);
        add(v.ownerAccess, "Kwame", phone, true).statusCode(201);
        long again = row(v.ownerAccess, id).getLong("addedAt");
        assertTrue(again > added);
        ViewerFixture.changePin(client, phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN, device,
                ViewerFixture.KNOWN_ROLES).statusCode(200).body("profitSwitchAt", equalTo(again));

        StaffFixture staff = StaffFixture.create(client);
        client.login(staff.owner.phone, AuthClient.PIN, staff.owner.deviceId).statusCode(200)
                .body("$", not(hasKey("profitSwitchAt")));
        client.refresh(staff.owner.refresh(), staff.owner.deviceId).statusCode(200)
                .body("$", not(hasKey("profitSwitchAt")));
        client.refresh(staff.refresh, staff.deviceId).statusCode(200).body("$", not(hasKey("profitSwitchAt")));
    }

    // ---------------------------------------------------------------- the calls, also for other tests

    static io.restassured.specification.RequestSpecification owner(String access) {
        return given().auth().oauth2(access).contentType(ContentType.JSON);
    }

    static ValidatableResponse add(String access, String name, String phone, boolean seesProfit) {
        return owner(access).body(Map.of("name", name, "phone", phone, "tempPin", StaffFixture.TEMP_PIN,
                "seesProfit", seesProfit)).post("/v1/viewers").then();
    }

    static ValidatableResponse setSeesProfit(String access, String id, boolean on) {
        return owner(access).body(Map.of("seesProfit", on)).post("/v1/viewers/" + id + "/sees-profit").then();
    }

    /** One of {@link #BY_ID} with a body that would be right. */
    static ValidatableResponse call(String access, String id, String call) {
        Map<String, Object> body = new HashMap<>();
        if (call.equals("/sees-profit")) {
            body.put("seesProfit", false);
        } else if (call.equals("/reset-pin")) {
            body.put("tempPin", StaffFixture.TEMP_PIN);
        }
        return owner(access).body(body).post("/v1/viewers/" + id + call).then();
    }

    static List<Map<String, Object>> list(String access) {
        return owner(access).get("/v1/viewers").then().statusCode(200).extract().jsonPath().getList("");
    }

    static JsonPath row(String access, String id) {
        return owner(access).get("/v1/viewers").then().statusCode(200).extract().jsonPath()
                .setRootPath("find { it.id == '" + id + "' }");
    }
}
