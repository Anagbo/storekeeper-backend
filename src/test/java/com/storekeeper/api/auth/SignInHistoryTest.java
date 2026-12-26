package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The sign-in history in auth_audit (V23): which rows each flow writes, what they hold, how long they stay. */
@QuarkusTest
class SignInHistoryTest {

    static final String WRONG_PIN = "731946";
    static final String WRONG_CODE = "AAAA-BBBB-CCCC";

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource dataSource;

    @Test
    void aSignInAndAWrongPinEachWriteOneRow() throws SQLException {
        MovableClock clock = MovableClock.install();
        AuthClient.Owner o = client.newOwner();
        client.login(o.phone, WRONG_PIN, o.deviceId).statusCode(401);
        clock.advance(Duration.ofSeconds(1));
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);

        // The refused request answered 401 and its row is still there.
        assertEquals(List.of("SIGN_IN_FAILED", "SIGN_IN_OK"), kinds(userId(o)));
        assertEquals(List.of(o.shopId + " " + o.deviceId, o.shopId + " " + o.deviceId), texts(
                "SELECT shop_id || ' ' || device_id FROM auth_audit WHERE user_id = ?", userId(o)));
    }

    @Test
    void theFifthWrongTryAlsoWritesLockedAndTriesDuringTheLockWriteNothing() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 5; i++) {
            client.login(o.phone, WRONG_PIN, o.deviceId).statusCode(401);
        }
        assertEquals(5, count(userId(o), "SIGN_IN_FAILED"));
        assertEquals(1, count(userId(o), "SIGN_IN_LOCKED"));

        client.login(o.phone, WRONG_PIN, o.deviceId).statusCode(401);
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(401);
        client.recover(o.phone, WRONG_CODE, "135790", o.deviceId).statusCode(401);
        assertEquals(6, kinds(userId(o)).size());
    }

    @Test
    void aWrongRecoveryCodeHasItsOwnKindAndSoHasARecovery() throws SQLException {
        MovableClock clock = MovableClock.install();
        AuthClient.Owner o = client.newOwner();
        client.recover(o.phone, WRONG_CODE, "135790", o.deviceId).statusCode(401);
        assertEquals(List.of("RECOVERY_FAILED"), kinds(userId(o)));

        clock.advance(Duration.ofSeconds(1));
        client.recover(o.phone, (String) o.session.get("recoveryCode"), "135790", o.deviceId).statusCode(200);
        assertEquals(List.of("RECOVERY_FAILED", "PIN_RECOVERED"), kinds(userId(o)));
    }

    @Test
    void aChangedPinAndAStaffResetHaveTheirOwnKinds() throws SQLException {
        MovableClock clock = MovableClock.install();
        StaffFixture s = StaffFixture.create(client); // ends with the salesperson's own change-pin
        clock.advance(Duration.ofSeconds(1));
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body(Map.of("tempPin", "650417"))
                .post("/v1/shops/" + s.owner.shopId + "/staff/" + s.userId + "/reset-pin").then().statusCode(204);
        assertEquals(List.of("PIN_CHANGED", "STAFF_PIN_RESET"), kinds(UUID.fromString(s.userId)));
        assertTrue(kinds(userId(s.owner)).isEmpty(), "the reset is on the salesperson's history");
    }

    @Test
    void anUnknownNumberWritesNothing() throws SQLException {
        UUID device = UUID.randomUUID();
        String phone = AuthClient.newPhone();
        client.login(phone, WRONG_PIN, device).statusCode(401);
        client.recover(phone, WRONG_CODE, "135790", device).statusCode(401);
        assertTrue(texts("SELECT event_type FROM auth_audit WHERE device_id = ?", device).isEmpty());
    }

    @Test
    void noRowHoldsAPinACodeATokenOrThePhone() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        client.login(o.phone, WRONG_PIN, o.deviceId).statusCode(401);
        client.recover(o.phone, WRONG_CODE, "135790", o.deviceId).statusCode(401);
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);
        // Only the text and number columns could hold one; ids and times are left out, as random
        // digits in them could look like a PIN.
        for (String row : texts("""
                SELECT (to_jsonb(a) - 'id' - 'shop_id' - 'user_id' - 'device_id' - 'at')::text
                FROM auth_audit a WHERE user_id = ?""", userId(o))) {
            for (String secret : List.of(WRONG_PIN, AuthClient.PIN, "135790", WRONG_CODE, o.phone, o.refresh(),
                    (String) o.session.get("recoveryCode"), client.ip)) {
                assertFalse(row.contains(secret), "a history row holds something it must not");
            }
        }
    }

    @Test
    void oldRowsAreDeletedByKindAndNeverMoreThanTheLimit() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        UUID user = userId(o);
        Instant now = Instant.now();
        try (Connection c = dataSource.getConnection()) {
            AuthAudit.record(c, AuthAudit.SIGN_IN_OK, null, user, null, now.minus(Duration.ofDays(91)));
            AuthAudit.record(c, AuthAudit.SIGN_IN_FAILED, null, user, null, now.minus(Duration.ofDays(89)));
            AuthAudit.record(c, AuthAudit.PIN_CHANGED, null, user, null, now.minus(Duration.ofDays(364)));
            AuthAudit.record(c, AuthAudit.SUPPORT_PIN_RESET, null, user, null, now.minus(Duration.ofDays(366)));
            AuthAudit.record(c, AuthAudit.OWNER_NEW_RECOVERY_CODE, null, user, null, now.minus(Duration.ofDays(900)));
            while (AuthAudit.deleteOld(c, now) > 0) {
                // until nothing old is left, whatever other tests wrote
            }
            assertEquals(List.of("OWNER_NEW_RECOVERY_CODE", "PIN_CHANGED", "SIGN_IN_FAILED"), kinds(user));

            Sql.update(c, """
                    INSERT INTO auth_audit (id, user_id, event_type, at)
                    SELECT gen_random_uuid(), ?, 'SIGN_IN_OK', ? FROM generate_series(1, ?)""",
                    user, now.minus(Duration.ofDays(100)), AuthAudit.DELETE_AT_MOST + 3);
            assertEquals(AuthAudit.DELETE_AT_MOST, AuthAudit.deleteOld(c, now));
            assertEquals(3, AuthAudit.deleteOld(c, now));
        }
    }

    // ---- helpers

    static UUID userId(AuthClient.Owner o) {
        return UUID.fromString((String) o.session.get("userId"));
    }

    /** The user's history kinds, oldest first. */
    List<String> kinds(UUID user) throws SQLException {
        return texts("SELECT event_type FROM auth_audit WHERE user_id = ? ORDER BY at", user);
    }

    long count(UUID user, String kind) throws SQLException {
        return kinds(user).stream().filter(kind::equals).count();
    }

    List<String> texts(String sql, UUID id) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return Sql.list(c, sql, rs -> rs.getString(1), id);
        }
    }
}
