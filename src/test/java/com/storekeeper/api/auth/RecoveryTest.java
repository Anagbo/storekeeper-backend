package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class RecoveryTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource dataSource;

    @Test
    void recoveryCodeWorksOnceAndIssuesANewOne() {
        AuthClient.Owner o = client.newOwner();
        String code = (String) o.session.get("recoveryCode");
        UUID device = UUID.randomUUID();

        String next = client.recover(o.phone, code.toLowerCase(), "135790", device)
                .statusCode(200)
                .body("role", equalTo("owner"))
                .body("refreshToken", notNullValue())
                .extract().path("recoveryCode");
        assertNotEquals(code, next);

        client.recover(o.phone, code, "246802", device)
                .statusCode(401).body("error", equalTo("invalid_credentials"));
        client.login(o.phone, AuthClient.PIN, device).statusCode(401);
        client.login(o.phone, "135790", device).statusCode(200);
        client.refresh(o.refresh()).statusCode(401); // the old sessions ended

        client.recover(o.phone, next, "246802", device).statusCode(200);
        client.login(o.phone, "246802", device).statusCode(200);
    }

    @Test
    void recoveryWorksWhileThePinIsLocked() {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 5; i++) {
            client.login(o.phone, "111111", o.deviceId).statusCode(401);
        }
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(401); // locked
        client.recover(o.phone, (String) o.session.get("recoveryCode"), "135790", o.deviceId).statusCode(200);
        client.login(o.phone, "135790", o.deviceId).statusCode(200);
    }

    // ---- a signed-in owner makes a new recovery code

    ValidatableResponse newCode(String access, String pin) {
        return client.req().auth().oauth2(access).body(Map.of("pin", pin))
                .post("/v1/auth/new-recovery-code").then();
    }

    @Test
    void aNewCodeReplacesTheOldOne() {
        AuthClient.Owner o = client.newOwner();
        String old = (String) o.session.get("recoveryCode");
        String fresh = newCode(o.access(), AuthClient.PIN).statusCode(200)
                .body("recoveryCode", matchesPattern("[2-9A-Z]{4}-[2-9A-Z]{4}-[2-9A-Z]{4}"))
                .extract().path("recoveryCode");
        assertNotEquals(old, fresh);
        client.recover(o.phone, old, "135790", o.deviceId).statusCode(401);
        client.recover(o.phone, fresh, "135790", o.deviceId).statusCode(200);
    }

    @Test
    void aWrongPinIsRefusedAndCountedTowardsTheLockout() {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 5; i++) {
            newCode(o.access(), "111111").statusCode(401).body("error", equalTo("invalid_credentials"));
        }
        newCode(o.access(), AuthClient.PIN).statusCode(401); // locked
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(401);
        // The old code still works: nothing was replaced.
        client.recover(o.phone, (String) o.session.get("recoveryCode"), "135790", o.deviceId).statusCode(200);
    }

    @Test
    void aSalespersonAndAnAnonymousCallerAreRefused() {
        StaffFixture s = StaffFixture.create(client);
        newCode(s.access, StaffFixture.NEW_PIN).statusCode(403);
        client.post("/v1/auth/new-recovery-code", Map.of("pin", StaffFixture.NEW_PIN)).statusCode(401);
        client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200)
                .body("$", not(hasKey("needsRecoveryCode")));
    }

    @Test
    void afterASupportResetTheOwnerIsToldToMakeANewCode() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200).body("needsRecoveryCode", equalTo(false));
        // Support step 5 marks the old code used.
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "UPDATE recovery_code SET used_at = now() WHERE user_id = ?::uuid AND used_at IS NULL")) {
            ps.setString(1, (String) o.session.get("userId"));
            ps.executeUpdate();
        }
        String access = client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200)
                .body("needsRecoveryCode", equalTo(true)).extract().path("accessToken");
        newCode(access, AuthClient.PIN).statusCode(200);
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200).body("needsRecoveryCode", equalTo(false));
    }

    @Test
    void wrongCodeAndUnknownPhoneGetTheSameError() {
        AuthClient.Owner o = client.newOwner();
        client.recover(o.phone, "AAAA-BBBB-CCCC", "135790", o.deviceId)
                .statusCode(401).body("error", equalTo("invalid_credentials"));
        client.recover(AuthClient.newPhone(), "AAAA-BBBB-CCCC", "135790", o.deviceId)
                .statusCode(401).body("error", equalTo("invalid_credentials"));
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);
    }
}
