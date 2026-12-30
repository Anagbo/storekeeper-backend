package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.storekeeper.api.access.TestPlans;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** What is done with a viewer is kept and he can read it; when he is out he hears who did it and when. */
@QuarkusTest
class ViewerEventsTest {

    /** The owner's name in {@link AuthClient#register}. */
    static final String OWNER_NAME = "Ama";

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    @Test
    void everythingDoneIsKeptOnceAndNothingWhenNothingChanged() {
        AuthClient.Owner o = client.newOwner();
        String phone = AuthClient.newPhone();
        long before = Instant.now().toEpochMilli();
        String id = ViewersTest.add(o.access(), "Kwame", phone, true).statusCode(201).extract().path("userId");
        assertEquals(List.of("added"), kinds(o.access()));
        for (boolean on : new boolean[] {true, false, false, true, true}) {
            ViewersTest.setSeesProfit(o.access(), id, on).statusCode(204);
        }
        assertEquals(List.of("profit_on", "profit_off", "added"), kinds(o.access()));
        ViewersTest.call(o.access(), id, "/reset-pin").statusCode(204);

        UUID device = UUID.randomUUID();
        ViewerFixture.changePin(client, phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN, device,
                ViewerFixture.KNOWN_ROLES).statusCode(200);
        for (int i = 0; i < 2; i++) {
            ViewersTest.owner(o.access()).post("/v1/devices/" + device + "/revoke").then().statusCode(200);
        }
        for (int i = 0; i < 2; i++) {
            ViewersTest.owner(o.access()).post("/v1/devices/" + device + "/remove").then().statusCode(204);
        }
        ViewersTest.call(o.access(), id, "/remove").statusCode(204);
        ViewersTest.call(o.access(), id, "/remove").statusCode(404);

        // Off from the start shows from the first day, also when he is added again; the old ones stay.
        ViewersTest.add(o.access(), "Kwame Mensah", phone, false).statusCode(201);
        List<String> all = List.of("profit_off", "added_again", "removed", "phone_removed", "phone_blocked", "pin_reset",
                "profit_on", "profit_off", "added");
        assertEquals(all, kinds(o.access()));

        String his = ViewerFixture.changePin(client, phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN,
                UUID.randomUUID(), ViewerFixture.KNOWN_ROLES).statusCode(200).extract().path("accessToken");
        List<Map<String, Object>> events = events(his);
        assertEquals(events(o.access()), events, "he reads what the owner reads");
        assertEquals(all, events.stream().map(e -> e.get("kind")).toList());
        for (Map<String, Object> e : events) {
            assertEquals(Set.of("id", "viewerId", "viewerName", "kind", "byName", "at"), e.keySet());
            assertEquals(id, e.get("viewerId"));
            assertEquals(OWNER_NAME, e.get("byName"));
            assertTrue((long) e.get("at") >= before && (long) e.get("at") <= Instant.now().toEpochMilli());
        }
        assertEquals("Kwame Mensah", events.get(1).get("viewerName"));
        assertEquals("Kwame", events.get(2).get("viewerName"), "the name he had then");
    }

    @Test
    void eachReadsHisOwn() {
        ViewerFixture v = ViewerFixture.create(client);
        ViewersTest.setSeesProfit(v.ownerAccess, v.userId.toString(), false).statusCode(204);
        String second = ViewersTest.add(v.ownerAccess, "Kwame", AuthClient.newPhone(), true).statusCode(201)
                .extract().path("userId");
        assertEquals(List.of(second, v.userId.toString()),
                events(v.ownerAccess).stream().map(e -> e.get("viewerId")).toList());
        assertEquals(List.of("profit_off"), kinds(v.access()));

        assertEquals(List.of(), events(client.newOwner().access()));
        StaffFixture staff = StaffFixture.create(client);
        read(staff.access).statusCode(403).body("error", equalTo("forbidden"));
        given().get("/v1/viewer-events").then().statusCode(401);
        ViewersTest.owner(v.ownerAccess).body("{}").post("/v1/viewer-events").then().statusCode(405);
        // A record is not a feature: also on the free plan.
        TestPlans.put(PlansAuthTest.owner(v.owner), "free");
        assertEquals(2, events(v.ownerAccess).size());
        assertEquals(1, events(v.access()).size());
    }

    @Test
    void theLastTwoHundredNewestFirst() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        try (Connection c = database.getConnection()) {
            assertEquals(205, Sql.update(c, """
                    INSERT INTO viewer_event (id, link_id, kind, viewer_name, by_id, by_name, at)
                    SELECT gen_random_uuid(), l.id, 'pin_reset', 'n' || n, l.owner_id, 'Ama', now()
                    FROM viewer_link l, generate_series(1, 205) n WHERE l.viewer_id = ? ORDER BY n""", v.userId));
        }
        List<Map<String, Object>> events = events(v.access());
        assertEquals(200, events.size());
        assertEquals("n205", events.get(0).get("viewerName"));
        assertEquals("n6", events.get(199).get("viewerName"));
    }

    /** On a phone someone of another owner uses too, only the sign-ins end: kept as long as one was ended. */
    @Test
    void aPhoneThatIsNotBlockedIsKeptWhenItEndsHisSignIn() {
        ViewerFixture v = ViewerFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        client.login(other.phone, AuthClient.PIN, v.deviceId).statusCode(200);
        for (int i = 0; i < 2; i++) {
            ViewersTest.owner(v.ownerAccess).post("/v1/devices/" + v.deviceId + "/revoke").then().statusCode(200)
                    .body("deviceBlocked", equalTo(false));
        }
        assertEquals(List.of("phone_blocked"), kinds(v.ownerAccess));
        // A salesperson's phone is nobody's event.
        StaffFixture staff = StaffFixture.create(client);
        ViewersTest.owner(staff.owner.access()).post("/v1/devices/" + staff.deviceId + "/revoke").then().statusCode(200);
        assertEquals(List.of(), events(staff.owner.access()));
    }

    @Test
    void aRemovedViewerHearsWhoAndWhenButNeverAfterAWrongPin() {
        ViewerFixture v = ViewerFixture.create(client);
        long before = Instant.now().toEpochMilli();
        ViewerRemovalTest.remove(v).statusCode(204);
        for (ValidatableResponse told : List.of(
                ViewerRemovalTest.pull(v.access(), v.owner.shopId),
                ViewerRemovalTest.pull(v.access(), v.shop2),
                client.refresh(v.refresh(), v.deviceId),
                read(v.access()),
                ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES),
                ViewerFixture.changePin(client, v.phone, ViewerFixture.PIN, ViewerFixture.NEW_PIN, v.deviceId,
                        ViewerFixture.KNOWN_ROLES))) {
            told(told, "removed_from_shop", "removedByName", "removedAt", before);
        }
        ViewerFixture.login(client, v.phone, "111999", v.deviceId, ViewerFixture.KNOWN_ROLES).statusCode(401)
                .body("error", equalTo("invalid_credentials")).body("size()", equalTo(1));

        // A salesperson's answer is what it was.
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        ViewerRemovalTest.pull(s.access, s.owner.shopId).statusCode(403)
                .body("error", equalTo("removed_from_shop")).body("size()", equalTo(2));
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("removed_from_shop")).body("size()", equalTo(2));
    }

    @Test
    void onABlockedPhoneHeHearsWhoAndWhen() {
        for (String how : List.of("revoke", "remove")) {
            ViewerFixture v = ViewerFixture.create(client);
            long before = Instant.now().toEpochMilli();
            ViewersTest.owner(v.ownerAccess).post("/v1/devices/" + v.deviceId + "/" + how).then()
                    .statusCode(how.equals("revoke") ? 200 : 204);
            for (ValidatableResponse told : List.of(
                    ViewerRemovalTest.pull(v.access(), v.owner.shopId),
                    client.refresh(v.refresh(), v.deviceId),
                    read(v.access()),
                    ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES),
                    ViewerFixture.changePin(client, v.phone, ViewerFixture.PIN, ViewerFixture.NEW_PIN, v.deviceId,
                            ViewerFixture.KNOWN_ROLES))) {
                told(told, "device_revoked", "byName", "at", before);
            }
            ViewerFixture.login(client, v.phone, "111999", v.deviceId, ViewerFixture.KNOWN_ROLES).statusCode(401)
                    .body("size()", equalTo(1));
            // On another phone he is as he was, and reads what happened.
            String elsewhere = ViewerFixture.login(client, v.phone, ViewerFixture.PIN, UUID.randomUUID(),
                    ViewerFixture.KNOWN_ROLES).statusCode(200).extract().path("accessToken");
            assertEquals(List.of(how.equals("revoke") ? "phone_blocked" : "phone_removed"), kinds(elsewhere));
        }
    }

    /** A salesperson's phone says what it said, and a viewer does not learn another owner's name from one. */
    @Test
    void nobodyElseHearsANameOnABlockedPhone() {
        StaffFixture s = StaffFixture.create(client);
        ViewersTest.owner(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke").then().statusCode(200);
        ViewerRemovalTest.pull(s.access, s.owner.shopId).statusCode(403)
                .body("error", equalTo("device_revoked")).body("size()", equalTo(2));
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked")).body("size()", equalTo(2));
        ViewerFixture stranger = ViewerFixture.create(client);
        ViewerFixture.login(client, stranger.phone, ViewerFixture.PIN, s.deviceId, ViewerFixture.KNOWN_ROLES)
                .statusCode(403).body("error", equalTo("device_revoked")).body("size()", equalTo(2));
    }

    private static void told(ValidatableResponse r, String code, String name, String time, long notBefore) {
        Map<String, Object> body = r.statusCode(403).extract().jsonPath().getMap("");
        assertEquals(Set.of("error", "message", name, time), body.keySet());
        assertEquals(code, body.get("error"));
        assertEquals(OWNER_NAME, body.get(name));
        long at = (long) body.get(time);
        assertTrue(at >= notBefore && at <= Instant.now().toEpochMilli(), time + " " + at);
    }

    private static ValidatableResponse read(String access) {
        return given().auth().oauth2(access).get("/v1/viewer-events").then();
    }

    private static List<Map<String, Object>> events(String access) {
        return read(access).statusCode(200).extract().jsonPath().getList("");
    }

    private static List<Object> kinds(String access) {
        return events(access).stream().map(e -> e.get("kind")).toList();
    }
}
