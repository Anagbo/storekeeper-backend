package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Sign-in with a temp PIN says whose account it is ({@code role}), and only once the PIN is right.
 * Whole bodies are compared, so a new field anywhere fails. No PIN or number is in a message.
 */
@QuarkusTest
class PinChangeRoleTest {

    static final String WRONG_PIN = SupportResetTest.WRONG_PIN;
    static final Map<String, Object> REFUSED = Map.of("error", "invalid_credentials");

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource dataSource;

    @Test
    void anOwnerAfterASupportResetGetsRoleOwner() throws Exception {
        AuthClient.Owner o = client.newOwner();
        String tempPin = supportReset(o, Instant.now());
        assertEquals(Map.of("error", "pin_change_required", "role", "owner"),
                body(403, o.phone, tempPin, o.deviceId));
    }

    @Test
    void aSalespersonAfterTheOwnersResetGetsRoleSalesperson() {
        StaffFixture s = resetSalesperson();
        assertEquals(Map.of("error", "pin_change_required", "role", "salesperson"),
                body(403, s.phone, StaffFixture.TEMP_PIN, s.deviceId));
    }

    @Test
    void aWrongPinForTheSameAccountsGetsTheOldAnswerAndNoRole() throws Exception {
        AuthClient.Owner o = client.newOwner();
        supportReset(o, Instant.now());
        assertEquals(REFUSED, body(401, o.phone, WRONG_PIN, o.deviceId));
        StaffFixture s = resetSalesperson();
        assertEquals(REFUSED, body(401, s.phone, WRONG_PIN, s.deviceId));
    }

    @Test
    void anExpiredTempPinGetsTheOldAnswerAndNoRole() throws Exception {
        MovableClock clock = MovableClock.install();
        AuthClient.Owner o = client.newOwner();
        String tempPin = supportReset(o, clock.now());
        clock.advance(Duration.ofHours(24));
        assertEquals(REFUSED, body(401, o.phone, tempPin, o.deviceId));
    }

    @Test
    void aLockedAccountGetsTheOldAnswerAndNoRoleEvenWithTheRightTempPin() throws Exception {
        AuthClient.Owner o = client.newOwner();
        lockedAnswersStayTheSame(o.phone, supportReset(o, Instant.now()), o.deviceId);
        StaffFixture s = resetSalesperson();
        lockedAnswersStayTheSame(s.phone, StaffFixture.TEMP_PIN, s.deviceId);
    }

    // ---- helpers

    void lockedAnswersStayTheSame(String phone, String tempPin, UUID deviceId) {
        for (int i = 0; i < AuthService.MAX_FAILED; i++) {
            assertEquals(REFUSED, body(401, phone, WRONG_PIN, deviceId));
        }
        assertEquals(REFUSED, body(401, phone, tempPin, deviceId));
    }

    Map<String, Object> body(int status, String phone, String pin, UUID deviceId) {
        // Not RestAssured's own check: when it fails it prints the request, PIN and number included.
        Response r = client.login(phone, pin, deviceId).extract().response();
        assertEquals(status, r.statusCode());
        return r.jsonPath().getMap("");
    }

    String supportReset(AuthClient.Owner o, Instant now) throws SQLException, SupportReset.Refused {
        try (Connection c = dataSource.getConnection()) {
            return SupportReset.reset(c, SupportResetTest.userId(o), now);
        }
    }

    /** A salesperson with a PIN of their own, whose owner then gave them a temp PIN. */
    StaffFixture resetSalesperson() {
        StaffFixture s = StaffFixture.create(client);
        client.req().auth().oauth2(s.owner.access()).body(Map.of("tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + s.owner.shopId + "/staff/" + s.userId + "/reset-pin").then().statusCode(204);
        return s;
    }
}
