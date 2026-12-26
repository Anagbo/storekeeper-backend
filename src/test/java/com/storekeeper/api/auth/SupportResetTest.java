package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The support reset (SupportReset): what it changes, when its temp PIN stops, whom it refuses and
 * what it prints. Assertion messages never hold a PIN, a code or a number.
 */
@QuarkusTest
class SupportResetTest {

    static final String WRONG_PIN = "731946";
    static final Pattern SIX_DIGITS = Pattern.compile("(?<![0-9])[0-9]{6}(?![0-9])");

    final AuthClient client = new AuthClient();

    /** What the last {@link #run} printed, questions included. */
    final List<String> output = new ArrayList<>();

    @Inject
    AgroalDataSource dataSource;

    // ---- the transaction

    @Test
    void aResetSetsATempPinAndClearsTheLockInOneGo() throws Exception {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 5; i++) {
            client.login(o.phone, WRONG_PIN, o.deviceId).statusCode(401);
        }
        Instant now = Instant.parse("2026-12-26T10:00:00Z");
        String tempPin;
        try (Connection c = dataSource.getConnection()) {
            tempPin = SupportReset.reset(c, userId(o), now);
        }
        assertEquals("true 0 true 2026-12-27 10:00:00", text("""
                SELECT must_change_pin || ' ' || failed_attempts || ' ' || (locked_until IS NULL) || ' '
                       || to_char(temp_pin_expires_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS')
                FROM app_user WHERE id = ?""", userId(o)));
        assertEquals("true", text("SELECT bool_and(used_at IS NOT NULL)::text FROM recovery_code WHERE user_id = ?",
                userId(o)));
        assertEquals(o.shopId + " true true", text("""
                SELECT shop_id || ' ' || (device_id IS NULL) || ' ' || (at = '2026-12-26T10:00:00Z')
                FROM auth_audit WHERE user_id = ? AND event_type = 'SUPPORT_PIN_RESET'""", userId(o)));
        assertTrue(SecretHash.matches(tempPin, text("SELECT pin_hash FROM app_user WHERE id = ?", userId(o))),
                "the PIN given is the PIN stored");
    }

    @Test
    void theOwnerMustChooseANewPinAndTheOldPinAndCodeAreDead() throws Exception {
        AuthClient.Owner o = client.newOwner();
        String tempPin = resetAndReadPin(o);
        client.login(o.phone, tempPin, o.deviceId).statusCode(403).body("error", equalTo("pin_change_required"));
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(401);
        client.recover(o.phone, (String) o.session.get("recoveryCode"), "135790", o.deviceId).statusCode(401);
        client.changePin(o.phone, tempPin, "860241", o.deviceId).statusCode(200);
        client.login(o.phone, "860241", o.deviceId).statusCode(200);
    }

    @Test
    void aResetEndsEverySignInOfTheOwnerAndNobodyElses() throws Exception {
        StaffFixture s = StaffFixture.create(client);
        String second = client.login(s.owner.phone, AuthClient.PIN, UUID.randomUUID()).statusCode(200)
                .extract().path("refreshToken");
        resetAndReadPin(s.owner);
        client.refresh(s.owner.refresh()).statusCode(401);
        client.refresh(second).statusCode(401);
        assertEquals("0", text("SELECT count(*)::text FROM refresh_token WHERE user_id = ? AND revoked_at IS NULL",
                userId(s.owner)));
        client.refresh(s.refresh).statusCode(200);
    }

    @Test
    void aFailureHalfwayKeepsNothing() throws Exception {
        AuthClient.Owner o = client.newOwner();
        List<String> before = state(userId(o));
        try (Connection c = dataSource.getConnection()) {
            Connection failing = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        // The last write of the transaction.
                        if (method.getName().equals("prepareStatement") && ((String) args[0]).contains("auth_audit")) {
                            throw new SQLException("no history row");
                        }
                        try {
                            return method.invoke(c, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            assertThrows(SQLException.class, () -> SupportReset.reset(failing, userId(o), Instant.now()));
        }
        assertTrue(before.equals(state(userId(o))), "something was kept");
        client.refresh(o.refresh()).statusCode(200);
    }

    // ---- the 24 hours

    @Test
    void anExpiredTempPinIsAnsweredLikeAWrongOne() throws Exception {
        MovableClock clock = MovableClock.install();
        AuthClient.Owner o = client.newOwner();
        String tempPin;
        try (Connection c = dataSource.getConnection()) {
            tempPin = SupportReset.reset(c, userId(o), clock.now());
        }
        clock.advance(Duration.ofHours(24).minusSeconds(1));
        client.login(o.phone, tempPin, o.deviceId).statusCode(403).body("error", equalTo("pin_change_required"));
        clock.advance(Duration.ofSeconds(1));
        String expired = client.login(o.phone, tempPin, o.deviceId).statusCode(401).extract().asString();
        String wrong = client.login(o.phone, WRONG_PIN, o.deviceId).statusCode(401).extract().asString();
        assertTrue(expired.equals(wrong), "an expired temp PIN gets its own answer");
        client.changePin(o.phone, tempPin, "860241", o.deviceId).statusCode(401)
                .body("error", equalTo("invalid_credentials"));
    }

    @Test
    void thePinTheOwnerThenChoosesDoesNotExpireAndASalespersonsTempPinNeverDoes() throws Exception {
        MovableClock clock = MovableClock.install();
        StaffFixture s = StaffFixture.create(client);
        String tempPin;
        try (Connection c = dataSource.getConnection()) {
            tempPin = SupportReset.reset(c, userId(s.owner), clock.now());
        }
        String access = client.changePin(s.owner.phone, tempPin, "860241", s.owner.deviceId).statusCode(200)
                .extract().path("accessToken");
        client.req().auth().oauth2(access).body(Map.of("tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + s.owner.shopId + "/staff/" + s.userId + "/reset-pin").then().statusCode(204);
        clock.advance(Duration.ofHours(48));
        client.login(s.owner.phone, "860241", s.owner.deviceId).statusCode(200);
        client.login(s.phone, StaffFixture.TEMP_PIN, s.deviceId).statusCode(403)
                .body("error", equalTo("pin_change_required"));
    }

    // ---- the conversation

    @Test
    void theOutputShowsTheShopThreeDigitsAndThePinOnceAndNoOtherSecret() throws Exception {
        AuthClient.Owner o = client.newOwner();
        String tempPin = resetAndReadPin(o);
        String all = String.join("\n", output);
        assertTrue(all.contains("Shop: Ama Provisions"));
        assertTrue(all.contains("ends in: " + o.phone.substring(o.phone.length() - 3)));
        assertEquals(2, all.split(tempPin, -1).length, "the temp PIN is shown exactly once");
        noOtherSecret(o, all);
    }

    @Test
    void aDryRunChangesNothingAndShowsNoPin() throws Exception {
        AuthClient.Owner o = client.newOwner();
        List<String> before = state(userId(o));
        assertFalse(run(true, o.phone, "yes"));
        assertTrue(before.equals(state(userId(o))), "a dry run changed something");
        String all = String.join("\n", output);
        assertTrue(all.contains("DRY RUN: nothing was changed."));
        assertFalse(SIX_DIGITS.matcher(all).find(), "a dry run shows six digits");
        noOtherSecret(o, all);
        client.refresh(o.refresh()).statusCode(200);
    }

    @Test
    void anythingButYesStops() throws Exception {
        AuthClient.Owner o = client.newOwner();
        List<String> before = state(userId(o));
        assertFalse(run(false, o.phone, "y"));
        assertFalse(run(false, o.phone));
        assertTrue(before.equals(state(userId(o))), "something changed without a yes");
    }

    @Test
    void aNumberWithNoAccountASalespersonAndADisabledOwnerAreRefused() throws Exception {
        assertFalse(run(false, AuthClient.newPhone(), "yes"));
        assertEquals("No account has that number. Nothing was changed.", output.get(output.size() - 1));
        assertFalse(run(false, "hello", "yes"));
        assertEquals("That is not a phone number. Nothing was changed.", output.get(output.size() - 1));

        StaffFixture s = StaffFixture.create(client);
        List<String> staffBefore = state(UUID.fromString(s.userId));
        assertFalse(run(false, s.phone, "yes"));
        assertTrue(output.get(output.size() - 1).startsWith("That number belongs to a salesperson."));
        assertFalse(String.join("\n", output).contains(s.phone), "the output holds the number");
        assertTrue(staffBefore.equals(state(UUID.fromString(s.userId))), "a salesperson was changed");

        try (Connection c = dataSource.getConnection()) {
            Sql.update(c, "UPDATE app_user SET disabled_at = now() WHERE id = ?", userId(s.owner));
        }
        List<String> ownerBefore = state(userId(s.owner));
        assertFalse(run(false, s.owner.phone, "yes"));
        assertEquals("That account is disabled. Nothing was changed.", output.get(output.size() - 1));
        assertTrue(ownerBefore.equals(state(userId(s.owner))), "a disabled owner was changed");
    }

    @Test
    void aGeneratedPinIsSixDigitsAndNeverWeak() {
        for (int i = 0; i < 20_000; i++) {
            String pin = SupportReset.randomPin();
            assertTrue(pin.matches("[0-9]{6}") && !WeakPins.isWeak(pin), "a generated PIN breaks the rules");
        }
    }

    @Test
    void theCommandNamesTheMissingSettingsAndNeverTheirValues() {
        assertEquals(List.of(SupportResetCommand.USER, SupportResetCommand.PASSWORD), SupportResetCommand.missing(
                Map.of(SupportResetCommand.URL, "jdbc:postgresql://db/x", SupportResetCommand.PASSWORD, " ")));
    }

    // ---- helpers

    static UUID userId(AuthClient.Owner o) {
        return UUID.fromString((String) o.session.get("userId"));
    }

    /** Runs the conversation with these typed lines, then end of input. */
    boolean run(boolean dryRun, String... typed) throws SQLException {
        output.clear();
        Deque<String> lines = new ArrayDeque<>(List.of(typed));
        try (Connection c = dataSource.getConnection()) {
            return SupportReset.run(c, dryRun, question -> {
                output.add(question);
                return lines.poll();
            }, output::add);
        }
    }

    /** A real run; the temp PIN as the support person reads it. */
    String resetAndReadPin(AuthClient.Owner o) throws SQLException {
        assertTrue(run(false, o.phone, "yes"));
        Matcher m = SIX_DIGITS.matcher(String.join("\n", output));
        assertTrue(m.find(), "no PIN shown");
        return m.group();
    }

    void noOtherSecret(AuthClient.Owner o, String all) throws SQLException {
        String hash = text("SELECT pin_hash FROM app_user WHERE id = ?", userId(o));
        for (String secret : List.of(o.phone, o.phone.substring(1), AuthClient.PIN, hash, "pbkdf2",
                (String) o.session.get("recoveryCode"), o.refresh(), o.access())) {
            assertFalse(all.contains(secret), "the output holds something it must not");
        }
    }

    /** Everything a reset touches, as text. */
    List<String> state(UUID user) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return Sql.list(c, """
                    SELECT to_jsonb(u)::text AS row FROM app_user u WHERE u.id = ?
                    UNION ALL SELECT to_jsonb(t)::text FROM refresh_token t WHERE t.user_id = ?
                    UNION ALL SELECT to_jsonb(r)::text FROM recovery_code r WHERE r.user_id = ?
                    UNION ALL SELECT to_jsonb(a)::text FROM auth_audit a WHERE a.user_id = ?
                    ORDER BY 1""", rs -> rs.getString(1), user, user, user, user);
        }
    }

    String text(String sql, UUID id) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return Sql.one(c, sql, rs -> rs.getString(1), id);
        }
    }
}
