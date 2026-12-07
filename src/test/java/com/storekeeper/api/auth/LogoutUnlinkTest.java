package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * POST /v1/auth/logout with {@code unlinkDevice}: the app undoes a sign-in it refused
 * (agent-handoff/backend-refused-signin.md, option a). Also what plain logout and 77/78 leave.
 */
@QuarkusTest
class LogoutUnlinkTest {

    final AuthClient client = new AuthClient();
    MovableClock clock;

    @Inject
    AgroalDataSource dataSource;

    @BeforeEach
    void clock() {
        clock = MovableClock.install();
    }

    ValidatableResponse logout(String refreshToken, Boolean unlinkDevice) {
        Map<String, Object> body = new HashMap<>();
        body.put("refreshToken", refreshToken);
        if (unlinkDevice != null) {
            body.put("unlinkDevice", unlinkDevice);
        }
        return client.post("/v1/auth/logout", body);
    }

    String signIn(String phone, String pin, UUID device) {
        clock.advance(Duration.ofMinutes(1));
        return client.login(phone, pin, device).statusCode(200).extract().path("refreshToken");
    }

    static String ownerId(StaffFixture s) {
        return (String) s.owner.session.get("userId");
    }

    void assertSignedIn(String ownerAccess, UUID device, String signedIn, String... users) {
        String d = "find { it.id == '%s' }".formatted(device);
        given().auth().oauth2(ownerAccess).get("/v1/devices")
                .then().statusCode(200)
                .body(d + ".signedInUserId", equalTo(signedIn))
                .body(d + ".users.userId", contains(users));
    }

    // ---- unlink

    @Test
    void unlinkPutsBackThePreviousLastSignedIn() {
        StaffFixture s = StaffFixture.create(client);
        Instant first = createdAt(s.refresh);
        signIn(s.owner.phone, AuthClient.PIN, s.deviceId);
        String again = signIn(s.phone, StaffFixture.NEW_PIN, s.deviceId);
        assertSignedIn(s.owner.access(), s.deviceId, s.userId, s.userId, ownerId(s));

        logout(again, true).statusCode(204);

        assertSignedIn(s.owner.access(), s.deviceId, ownerId(s), ownerId(s), s.userId);
        assertEquals(first, lastLoginAt(s.deviceId, s.userId));
        client.refresh(again).statusCode(401);
    }

    @Test
    void unlinkDeletesTheLinkWhenThereWasNoEarlierSignIn() {
        StaffFixture s = StaffFixture.create(client);
        String ownerRefresh = signIn(s.owner.phone, AuthClient.PIN, s.deviceId);
        assertSignedIn(s.owner.access(), s.deviceId, ownerId(s), ownerId(s), s.userId);

        logout(ownerRefresh, true).statusCode(204);

        assertSignedIn(s.owner.access(), s.deviceId, s.userId, s.userId);
        assertFalse(linked(s.deviceId, ownerId(s)));
        client.refresh(ownerRefresh).statusCode(401);
    }

    @Test
    void theOnlyPersonUnlinkingTakesThePhoneOffTheOwnersList() {
        StaffFixture s = StaffFixture.create(client);
        logout(s.refresh, true).statusCode(204);
        given().auth().oauth2(s.owner.access()).get("/v1/devices")
                .then().statusCode(200).body("id", not(hasItem(s.deviceId.toString())));
    }

    @Test
    void unlinkLeavesEverythingElseAlone() {
        SharedPhoneTest.Shop shop = new SharedPhoneTest().new Shop().ready();
        StaffFixture s = shop.staff;
        String owner = ownerId(s);
        String ownerRefresh = signIn(s.owner.phone, AuthClient.PIN, s.deviceId);
        List<String> before = everythingElse(s, ownerRefresh);
        assertTrue(before.stream().anyMatch(r -> r.contains("\"seller_user_id\"")), "the phone has a seller list");

        clock.advance(Duration.ofMinutes(1));
        logout(ownerRefresh, true).statusCode(204);

        assertEquals(before, everythingElse(s, ownerRefresh));
        assertFalse(linked(s.deviceId, owner));
        // Other sessions of the same person and of the other user still work; the phone is not blocked.
        client.refresh(s.owner.refresh()).statusCode(200);
        client.refresh(s.refresh).statusCode(200);
        client.login(s.owner.phone, AuthClient.PIN, s.deviceId).statusCode(200);
    }

    // ---- nothing to do

    @Test
    void anUnknownTokenChangesNothing() {
        StaffFixture s = StaffFixture.create(client);
        List<String> before = phone(s.deviceId);
        logout("not-a-token", true).statusCode(204);
        logout("", true).statusCode(204);
        assertEquals(before, phone(s.deviceId));
        client.refresh(s.refresh).statusCode(200);
    }

    @Test
    void anAlreadyRevokedTokenUnlinksNothing() {
        StaffFixture s = StaffFixture.create(client);
        String ownerRefresh = signIn(s.owner.phone, AuthClient.PIN, s.deviceId);
        logout(ownerRefresh, null).statusCode(204);
        List<String> before = phone(s.deviceId);

        logout(ownerRefresh, true).statusCode(204);

        assertEquals(before, phone(s.deviceId));
        assertTrue(linked(s.deviceId, ownerId(s)));
    }

    @Test
    void anExpiredTokenUnlinksNothing() {
        StaffFixture s = StaffFixture.create(client);
        String ownerRefresh = signIn(s.owner.phone, AuthClient.PIN, s.deviceId);
        clock.advance(Duration.ofDays(31));
        List<String> before = phone(s.deviceId);

        logout(ownerRefresh, true).statusCode(204);

        assertEquals(before, phone(s.deviceId));
        assertTrue(linked(s.deviceId, ownerId(s)));
    }

    // ---- plain logout, as before

    @Test
    void logoutWithoutUnlinkKeepsTheLink() {
        StaffFixture s = StaffFixture.create(client);
        String absent = signIn(s.owner.phone, AuthClient.PIN, s.deviceId);
        List<String> before = phone(s.deviceId);
        logout(absent, null).statusCode(204);
        assertEquals(before, phone(s.deviceId));
        assertSignedIn(s.owner.access(), s.deviceId, ownerId(s), ownerId(s), s.userId);
        client.refresh(absent).statusCode(401);

        String off = signIn(s.owner.phone, AuthClient.PIN, s.deviceId);
        before = phone(s.deviceId);
        logout(off, false).statusCode(204);
        assertEquals(before, phone(s.deviceId));
        assertSignedIn(s.owner.access(), s.deviceId, ownerId(s), ownerId(s), s.userId);
        client.refresh(off).statusCode(401);
    }

    // ---- someone of another owner's shop

    @Test
    void afterAnOutsiderUnlinksRevokeBlocksThePhoneAgain() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        String otherRefresh = signIn(other.phone, AuthClient.PIN, s.deviceId);

        logout(otherRefresh, true).statusCode(204);

        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/revoke")
                .then().statusCode(200).body("deviceBlocked", equalTo(true));
    }

    @Test
    void afterAnOutsiderUnlinksTheOwnerCanRemoveThePhone() {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner other = client.newOwner();
        String otherRefresh = signIn(other.phone, AuthClient.PIN, s.deviceId);
        RemovePhoneTest.removePhone(s.owner.access(), s.deviceId)
                .statusCode(409).body("error", equalTo("device_in_other_shops"));

        logout(otherRefresh, true).statusCode(204);

        RemovePhoneTest.removePhone(s.owner.access(), s.deviceId).statusCode(204);
        assertNotNull(RemovePhoneTest.state(s.deviceId).revokedAt());
    }

    // ---- 77 and 78 end the person's sessions on other phones

    @Test
    void recoveryEndsTheOwnersSessionsOnOtherPhones() {
        AuthClient.Owner o = client.newOwner();
        String onAnother = signIn(o.phone, AuthClient.PIN, UUID.randomUUID());
        client.recover(o.phone, (String) o.session.get("recoveryCode"), "135790", UUID.randomUUID())
                .statusCode(200);
        client.refresh(o.refresh()).statusCode(401);
        client.refresh(onAnother).statusCode(401);
    }

    @Test
    void aPinChangeEndsThePersonsSessionsOnOtherPhones() {
        StaffFixture s = StaffFixture.create(client);
        String onAnother = signIn(s.phone, StaffFixture.NEW_PIN, UUID.randomUUID());
        client.changePin(s.phone, StaffFixture.NEW_PIN, "246810", UUID.randomUUID()).statusCode(200);
        client.refresh(s.refresh).statusCode(401);
        client.refresh(onAnother).statusCode(401);
    }

    // ---- database

    /** The phone's row and every link to it. */
    List<String> phone(UUID deviceId) {
        return rows("""
                SELECT to_jsonb(d)::text FROM device d WHERE d.id = ?
                UNION ALL SELECT to_jsonb(du)::text FROM device_user du WHERE du.device_id = ?""",
                deviceId, deviceId);
    }

    /** Everything an unlink of {@code refresh} must leave as it was. */
    List<String> everythingElse(StaffFixture s, String refresh) {
        UUID owner = UUID.fromString(ownerId(s));
        UUID staff = UUID.fromString(s.userId);
        String family = "(SELECT family_id FROM refresh_token WHERE token_hash = ?)";
        String hash = SecretHash.tokenHash(refresh);
        return rows("""
                SELECT to_jsonb(u)::text FROM app_user u WHERE u.id IN (?, ?)
                UNION ALL SELECT to_jsonb(r)::text FROM recovery_code r WHERE r.user_id IN (?, ?)
                UNION ALL SELECT to_jsonb(t)::text FROM refresh_token t
                          WHERE t.user_id IN (?, ?) AND t.family_id <> %s
                UNION ALL SELECT to_jsonb(du)::text FROM device_user du
                          WHERE du.user_id IN (?, ?) AND NOT (du.user_id = ? AND du.device_id = ?)
                UNION ALL SELECT to_jsonb(d)::text FROM device d WHERE d.id = ?
                UNION ALL SELECT to_jsonb(ds)::text FROM device_shop ds WHERE ds.device_id = ?
                UNION ALL SELECT to_jsonb(dl)::text FROM device_sellers dl WHERE dl.device_id = ?""".formatted(family),
                owner, staff, owner, staff, owner, staff, hash, owner, staff, owner, s.deviceId,
                s.deviceId, s.deviceId, s.deviceId);
    }

    boolean linked(UUID deviceId, String userId) {
        return lastLoginAt(deviceId, userId) != null;
    }

    Instant lastLoginAt(UUID deviceId, String userId) {
        return time("SELECT last_login_at FROM device_user WHERE device_id = ? AND user_id = ?",
                deviceId, UUID.fromString(userId));
    }

    Instant createdAt(String refresh) {
        return time("SELECT created_at FROM refresh_token WHERE token_hash = ?", SecretHash.tokenHash(refresh));
    }

    Instant time(String sql, Object... params) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, OffsetDateTime.class).toInstant() : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    List<String> rows(String sql, Object... params) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            List<String> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            out.sort(null);
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
