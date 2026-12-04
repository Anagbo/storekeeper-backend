package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The new PIN must be 6 digits and differ from the temporary one. */
@QuarkusTest
class PinChangeRuleTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource dataSource;

    String phone;
    UUID userId;
    final UUID device = UUID.randomUUID();

    /** A salesperson who still has the temp PIN. */
    @BeforeEach
    void addSalesperson() {
        AuthClient.Owner o = client.newOwner();
        phone = AuthClient.newPhone();
        userId = UUID.fromString(given().auth().oauth2(o.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", phone, "tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + o.shopId + "/staff").then().statusCode(201).extract().path("userId"));
    }

    /** Everything a PIN change writes: the user, their tokens, the device and the link to it. */
    List<String> stored() throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            List<String> rows = new ArrayList<>();
            rows.addAll(Sql.list(c, "SELECT to_jsonb(t)::text FROM app_user t WHERE id = ?",
                    rs -> rs.getString(1), userId));
            rows.addAll(Sql.list(c, "SELECT to_jsonb(t)::text FROM refresh_token t WHERE user_id = ? ORDER BY id",
                    rs -> rs.getString(1), userId));
            rows.addAll(Sql.list(c, "SELECT to_jsonb(t)::text FROM device t WHERE id = ?",
                    rs -> rs.getString(1), device));
            rows.addAll(Sql.list(c, "SELECT to_jsonb(t)::text FROM device_user t WHERE user_id = ?",
                    rs -> rs.getString(1), userId));
            return rows;
        }
    }

    void refused(String newPin) throws SQLException {
        List<String> before = stored();
        client.changePin(phone, StaffFixture.TEMP_PIN, newPin, device)
                .statusCode(400).body("error", equalTo("invalid_newPin"));
        assertEquals(before, stored(), "a refused change writes nothing");
    }

    void theTempPinStillWaitsToBeChanged() {
        client.login(phone, StaffFixture.TEMP_PIN, device)
                .statusCode(403).body("error", equalTo("pin_change_required"));
    }

    @Test
    void theTempPinAgainIsRefusedAndADifferentPinWorks() throws SQLException {
        refused(StaffFixture.TEMP_PIN);
        theTempPinStillWaitsToBeChanged();
        client.changePin(phone, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, device).statusCode(200);
        client.login(phone, StaffFixture.NEW_PIN, device).statusCode(200);
    }

    @Test
    void aNewPinThatIsNotSixDigitsIsRefused() throws SQLException {
        for (String bad : List.of("", "86024", "8602417", "86024a", " 860241")) {
            refused(bad);
        }
        theTempPinStillWaitsToBeChanged();
    }

    @Test
    void theOldTempPinNoLongerSignsInAfterTheChange() {
        client.changePin(phone, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, device).statusCode(200);
        client.login(phone, StaffFixture.TEMP_PIN, device)
                .statusCode(401).body("error", equalTo("invalid_credentials"));
        client.changePin(phone, StaffFixture.TEMP_PIN, "592604", device)
                .statusCode(401).body("error", equalTo("invalid_credentials"));
    }
}
