package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** change-pin gives an owner a new recovery code after a support reset, once, and nobody else. */
@QuarkusTest
class NewCodeAfterResetTest {

    static final String SECOND_PIN = "592604";

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource dataSource;

    @Test
    void anOwnerGetsOneCodeAfterASupportResetAndNoneAtTheNextChange() throws Exception {
        AuthClient.Owner o = client.newOwner();
        String tempPin;
        try (Connection c = dataSource.getConnection()) {
            tempPin = SupportReset.reset(c, userId(o), Instant.now());
        }
        String code = client.changePin(o.phone, tempPin, "860241", o.deviceId).statusCode(200)
                .body("recoveryCode", matchesPattern("[2-9A-Z]{4}-[2-9A-Z]{4}-[2-9A-Z]{4}"))
                .body("needsRecoveryCode", equalTo(false))
                .extract().path("recoveryCode");
        client.changePin(o.phone, "860241", SECOND_PIN, o.deviceId).statusCode(200)
                .body("$", not(hasKey("recoveryCode")))
                .body("needsRecoveryCode", equalTo(false));
        client.recover(o.phone, code, "135790", o.deviceId).statusCode(200); // the code given is the one stored
    }

    @Test
    void anOwnerWhoStillHasACodeKeepsIt() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        update("UPDATE app_user SET must_change_pin = true WHERE id = ?", userId(o));
        client.changePin(o.phone, AuthClient.PIN, "860241", o.deviceId).statusCode(200)
                .body("$", not(hasKey("recoveryCode")));
        client.recover(o.phone, (String) o.session.get("recoveryCode"), "135790", o.deviceId).statusCode(200);
    }

    @Test
    void anOrdinaryChangeGivesNoCodeEvenWhenThereIsNone() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        update("UPDATE recovery_code SET used_at = now() WHERE user_id = ?", userId(o));
        client.changePin(o.phone, AuthClient.PIN, "860241", o.deviceId).statusCode(200)
                .body("$", not(hasKey("recoveryCode")))
                .body("needsRecoveryCode", equalTo(true));
    }

    @Test
    void aSalespersonNeverGetsACode() {
        StaffFixture s = StaffFixture.create(client); // has changed the temp PIN once already
        client.req().auth().oauth2(s.owner.access()).body(java.util.Map.of("tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + s.owner.shopId + "/staff/" + s.userId + "/reset-pin").then().statusCode(204);
        client.changePin(s.phone, StaffFixture.TEMP_PIN, SECOND_PIN, s.deviceId).statusCode(200)
                .body("$", not(hasKey("recoveryCode")))
                .body("$", not(hasKey("needsRecoveryCode")));
    }

    static UUID userId(AuthClient.Owner o) {
        return UUID.fromString((String) o.session.get("userId"));
    }

    void update(String sql, UUID id) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            Sql.update(c, sql, id);
        }
    }
}
