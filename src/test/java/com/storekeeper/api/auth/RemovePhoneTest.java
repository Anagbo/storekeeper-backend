package com.storekeeper.api.auth;

import static com.storekeeper.api.auth.ReinstateStaffTest.AGAIN_PIN;
import static com.storekeeper.api.auth.ReinstateStaffTest.LAST_PIN;
import static com.storekeeper.api.auth.SharedPhoneTest.json;
import static com.storekeeper.api.auth.SharedPhoneTest.reasons;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.TestPlans;
import io.agroal.api.AgroalDataSource;
import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Removing a phone (owner decision, 6 Dec 2026, option C): POST /v1/devices/{id}/remove. */
@QuarkusTest
class RemovePhoneTest {

    final AuthClient client = new AuthClient();
    final SharedPhoneTest shared = new SharedPhoneTest();

    static ValidatableResponse removePhone(String access, UUID deviceId) {
        return given().auth().oauth2(access).post("/v1/devices/" + deviceId + "/remove").then();
    }

    static ValidatableResponse devices(String access) {
        return given().auth().oauth2(access).get("/v1/devices").then().statusCode(200);
    }

    @Test
    void removingHidesThePhoneAndBlocksSignInRefreshAndSync() {
        StaffFixture s = StaffFixture.create(client);
        devices(s.owner.access()).body("id", hasItem(s.deviceId.toString()));
        removePhone(s.owner.access(), s.deviceId).statusCode(204);

        devices(s.owner.access()).body("id", not(hasItem(s.deviceId.toString())));
        client.refresh(s.refresh).statusCode(403).body("error", equalTo("device_revoked"));
        // The access token is still unexpired; sync checks the device as it is now.
        ReinstateStaffTest.push(s.access, s.owner.shopId, s.deviceId, s.userId).statusCode(403)
                .body("error", equalTo("device_revoked"));
        StaffEndpointsTest.pull(s.access, s.owner.shopId).statusCode(403).body("error", equalTo("device_revoked"));
        // Signing in again on it is refused and it never comes back to the list.
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked"));
        client.login(s.owner.phone, AuthClient.PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked"));
        devices(s.owner.access()).body("id", not(hasItem(s.deviceId.toString())));
        assertEquals("owner_removed", state(s.deviceId).reason());
        // The salesperson keeps their account: a new phone works.
        client.login(s.phone, StaffFixture.NEW_PIN, UUID.randomUUID()).statusCode(200);
    }

    @Test
    void sellerRowsAreFlaggedNotDeletedAndSoldByHistoryStays() {
        SharedPhoneTest.Shop s = shared.new Shop().ready();
        ObjectNode sale = s.sale(s.kofi);
        assertEquals(List.of(), reasons(s.push(s.staff.access, sale)));

        removePhone(s.owner.access(), s.phone).statusCode(204);

        List<Seller> rows = sellerRows(s.phone);
        assertEquals(1, rows.size(), "the row is kept");
        assertEquals(s.kofi, rows.get(0).userId().toString());
        assertNotNull(rows.get(0).removedAt(), "flagged");
        assertNull(rows.get(0).hash(), "no seller PIN left");
        assertFalse(state(s.phone).shared(), "no longer shared");
        JsonNode view = json(s.view(s.owner.access()).statusCode(200).extract().asString());
        assertFalse(view.get("shared").asBoolean());
        assertEquals(0, view.get("sellers").size());
        // The sale made on it still pulls with its seller.
        assertEquals(s.kofi, s.pulled(sale.get("id").asText()).get("soldBy").asText());
    }

    @Test
    void removingIsIdempotent() {
        SharedPhoneTest.Shop s = shared.new Shop().ready();
        removePhone(s.owner.access(), s.phone).statusCode(204);
        State first = state(s.phone);
        Instant flagged = sellerRows(s.phone).get(0).removedAt();
        removePhone(s.owner.access(), s.phone).statusCode(204);
        assertEquals(first, state(s.phone));
        assertEquals(flagged, sellerRows(s.phone).get(0).removedAt());
    }

    @Test
    void aPlainlyBlockedPhoneKeepsItsTimeWhenRemoved() {
        StaffFixture s = StaffFixture.create(client);
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke").then().statusCode(200);
        Instant blocked = state(s.deviceId).revokedAt();
        removePhone(s.owner.access(), s.deviceId).statusCode(204);
        assertEquals(new State(blocked, "owner_removed", false), state(s.deviceId));
    }

    @Test
    void aSalespersonIsRefused() {
        StaffFixture s = StaffFixture.create(client);
        removePhone(s.access, s.deviceId).statusCode(403).body("error", equalTo("owner_only"));
        removePhone(s.access, s.owner.deviceId).statusCode(403).body("error", equalTo("owner_only"));
        assertNull(state(s.deviceId).revokedAt());
        client.refresh(s.refresh).statusCode(200);
    }

    @Test
    void anotherOwnersPhoneIsRefused() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        removePhone(other.access(), s.deviceId).statusCode(404).body("error", equalTo("not_found"));
        removePhone(other.access(), s.owner.deviceId).statusCode(404);
        removePhone(s.owner.access(), UUID.randomUUID()).statusCode(404);
        removePhone(s.owner.access(), null).statusCode(400);
        assertNull(state(s.deviceId).revokedAt());
        client.refresh(s.refresh).statusCode(200);
    }

    /** Someone of another owner's shop signed in on it too: refused, and nothing changes for anyone. */
    @Test
    void aPhoneAlsoUsedOutsideTheOwnersShopsIsRefused() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        String otherRefresh = client.login(other.phone, AuthClient.PIN, s.deviceId).statusCode(200)
                .extract().path("refreshToken");
        removePhone(s.owner.access(), s.deviceId).statusCode(409).body("error", equalTo("device_in_other_shops"));
        assertNull(state(s.deviceId).revokedAt());
        devices(s.owner.access()).body("id", hasItem(s.deviceId.toString()));
        client.refresh(s.refresh).statusCode(200);
        client.refresh(otherRefresh).statusCode(200);
    }

    /** Removing a phone takes nothing a plan grants: it works without manage_staff in the plan. */
    @Test
    void noPlanRefusesIt() {
        StaffFixture s = StaffFixture.create(client);
        TestPlans.give(PlansAuthTest.owner(s.owner), TestPlans.allBut(Capability.MANAGE_STAFF), "{}");
        removePhone(s.owner.access(), s.deviceId).statusCode(204);
    }

    // ---- reinstate

    @Test
    void staffRemovedThenOwnerRemovedStaysBlockedAfterReinstate() {
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        // The removed salesperson's phone is still the owner's to remove.
        removePhone(s.owner.access(), s.deviceId).statusCode(204);
        ReinstateStaffTest.add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked"));
        assertEquals("owner_removed", state(s.deviceId).reason());
        devices(s.owner.access()).body("id", not(hasItem(s.deviceId.toString())));
    }

    @Test
    void ownerRemovedThenStaffRemovedStaysBlockedAfterReinstate() {
        StaffFixture s = StaffFixture.create(client);
        removePhone(s.owner.access(), s.deviceId).statusCode(204);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        ReinstateStaffTest.add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("device_revoked"));
    }

    @Test
    void aStaffRemovalAloneIsStillUndoneByReinstate() {
        StaffFixture s = StaffFixture.create(client);
        StaffEndpointsTest.remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        assertEquals("staff_removed", state(s.deviceId).reason());
        ReinstateStaffTest.add(s.owner.access(), s.owner.shopId, "Kofi", s.phone).statusCode(201);
        assertEquals(new State(null, null, false), state(s.deviceId));
        client.changePin(s.phone, AGAIN_PIN, LAST_PIN, s.deviceId).statusCode(200);
    }

    // ---- the list

    @Test
    void theListShowsABlockedPhoneAndHidesARemovedOne() {
        StaffFixture s = StaffFixture.create(client);
        UUID second = UUID.randomUUID();
        client.login(s.phone, StaffFixture.NEW_PIN, second).statusCode(200);
        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke").then().statusCode(200);
        removePhone(s.owner.access(), second).statusCode(204);
        devices(s.owner.access())
                .body("id", hasItem(s.deviceId.toString()))
                .body("id", not(hasItem(second.toString())))
                .body("find { it.id == '%s' }.revokedAt".formatted(s.deviceId), notNullValue());
        assertTrue(state(second).revokedAt() != null);
    }

    // ---- helpers

    record State(Instant revokedAt, String reason, boolean shared) {
    }

    record Seller(UUID userId, Instant removedAt, String hash) {
    }

    /** The phone's block and whether any shop has it shared. */
    static State state(UUID deviceId) {
        return one("""
                SELECT d.revoked_at, d.revoked_reason,
                       EXISTS (SELECT 1 FROM device_shop ds WHERE ds.device_id = d.id AND ds.shared) AS shared
                FROM device d WHERE d.id = ?""",
                rs -> new State(instant(rs, "revoked_at"), rs.getString("revoked_reason"), rs.getBoolean("shared")),
                deviceId).get(0);
    }

    static List<Seller> sellerRows(UUID deviceId) {
        return one("SELECT seller_user_id, removed_at, hash FROM device_sellers WHERE device_id = ?",
                rs -> new Seller(rs.getObject("seller_user_id", UUID.class), instant(rs, "removed_at"),
                        rs.getString("hash")),
                deviceId);
    }

    interface Row<T> {
        T map(ResultSet rs) throws SQLException;
    }

    private static <T> List<T> one(String sql, Row<T> row, UUID deviceId) {
        AgroalDataSource ds = Arc.container().instance(AgroalDataSource.class).get();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, deviceId);
            List<T> out = new java.util.ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(row.map(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
