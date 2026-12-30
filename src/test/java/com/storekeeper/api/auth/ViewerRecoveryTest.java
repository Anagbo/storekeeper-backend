package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A viewer's own recovery code: given at the change of a temp PIN, and only for as long as he is a viewer. */
@QuarkusTest
class ViewerRecoveryTest {

    static final String CODE = "[2-9A-Z]{4}-[2-9A-Z]{4}-[2-9A-Z]{4}";
    static final String THIRD_PIN = "558203";

    final AuthClient client = new AuthClient();
    final String phone = AuthClient.newPhone();
    final UUID device = UUID.randomUUID();
    AuthClient.Owner owner;
    String id;

    @Inject
    AgroalDataSource database;

    @BeforeEach
    void anOwnerAddsAViewer() {
        owner = client.newOwner();
        id = ViewersTest.add(owner.access(), "Nana", phone, true).statusCode(201).extract().path("userId");
    }

    @Test
    void theChangeOfATempPinGivesACodeTheFirstTimeAndAfterAReset() {
        Map<String, Object> session = firstSignIn();
        String first = (String) session.get("recoveryCode");
        assertEquals(false, session.get("needsRecoveryCode"));
        login(ViewerFixture.NEW_PIN).statusCode(200)
                .body("needsRecoveryCode", equalTo(false)).body("$", not(hasKey("recoveryCode")));
        // A change of his own PIN gives none and leaves the code he has.
        changePin(ViewerFixture.NEW_PIN, THIRD_PIN).statusCode(200).body("$", not(hasKey("recoveryCode")));

        resetPin();
        String second = changePin(StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN).statusCode(200)
                .body("recoveryCode", matchesPattern(CODE)).extract().path("recoveryCode");
        assertNotEquals(first, second);
        recover(first, THIRD_PIN).statusCode(401).body("error", equalTo("invalid_credentials"));
        recover(second, THIRD_PIN).statusCode(200);
    }

    /** The owner's reset cannot shut him out: until he uses the temp PIN, the code he has still works. */
    @Test
    void afterAnOwnersResetHisCodeStillWorks() {
        String code = (String) firstSignIn().get("recoveryCode");
        resetPin();
        recover(code, THIRD_PIN).statusCode(200).body("recoveryCode", matchesPattern(CODE));
        login(StaffFixture.TEMP_PIN).statusCode(401);
        login(THIRD_PIN).statusCode(200);
    }

    @Test
    void recoveryWorksOnceAndEndsHisOtherSignIns() {
        Map<String, Object> session = firstSignIn();
        String code = (String) session.get("recoveryCode");
        UUID other = UUID.randomUUID();
        String elsewhere = ViewerFixture.login(client, phone, ViewerFixture.NEW_PIN, other, ViewerFixture.KNOWN_ROLES)
                .statusCode(200).extract().path("refreshToken");

        UUID third = UUID.randomUUID();
        String next = ViewerFixture.recover(client, phone, code, THIRD_PIN, third, ViewerFixture.KNOWN_ROLES)
                .statusCode(200)
                .body("role", equalTo("viewer"))
                .body("shopIds", equalTo(List.of(owner.shopId.toString())))
                .body("needsRecoveryCode", equalTo(false))
                .extract().path("recoveryCode");
        assertNotEquals(code, next);
        client.refresh((String) session.get("refreshToken"), device).statusCode(401);
        client.refresh(elsewhere, other).statusCode(401);
        login(ViewerFixture.NEW_PIN).statusCode(401);
        recover(code, ViewerFixture.NEW_PIN).statusCode(401);
        recover(next, ViewerFixture.NEW_PIN).statusCode(200);
        client.refresh(owner.refresh(), owner.deviceId).statusCode(200); // the owner's own sign-in is not his
    }

    /** As a login: an app that would not know what a viewer is gets nothing, and the code is not used up. */
    @Test
    void anAppThatDoesNotKnowTheRoleMustBeUpdatedFirst() {
        String code = (String) firstSignIn().get("recoveryCode");
        for (List<String> known : Arrays.asList(null, List.of("owner", "salesperson"))) {
            ViewerFixture.recover(client, phone, code, THIRD_PIN, device, known).statusCode(403)
                    .body("error", equalTo("app_update_required")).body("size()", equalTo(1));
        }
        ViewerFixture.recover(client, phone, "AAAA-BBBB-CCCC", THIRD_PIN, device, null).statusCode(401)
                .body("error", equalTo("invalid_credentials"));
        recover(code, THIRD_PIN).statusCode(200);
        // An owner's app from before the field is not asked.
        client.recover(owner.phone, (String) owner.session.get("recoveryCode"), THIRD_PIN, owner.deviceId)
                .statusCode(200).body("role", equalTo("owner"));
    }

    @Test
    void aRemovedViewerDoesNotRecoverHimselfBackIn() throws SQLException {
        Map<String, Object> session = firstSignIn();
        String code = (String) session.get("recoveryCode");
        ViewersTest.call(owner.access(), id, "/remove").statusCode(204);

        recover(code, THIRD_PIN).statusCode(403).body("error", equalTo("removed_from_shop"))
                .body("removedByName", equalTo(ViewerEventsTest.OWNER_NAME));
        recover("AAAA-BBBB-CCCC", THIRD_PIN).statusCode(401).body("size()", equalTo(1));
        newCode((String) session.get("accessToken"), ViewerFixture.NEW_PIN).statusCode(403)
                .body("error", equalTo("removed_from_shop"));
        assertEquals("0", one("SELECT count(*) FROM refresh_token WHERE user_id = ? AND revoked_at IS NULL"));
        login(ViewerFixture.NEW_PIN).statusCode(403); // still the PIN he had: nothing was changed

        // Added again he starts with the temp PIN; the code from before does not work any more.
        ViewersTest.add(owner.access(), "Nana", phone, true).statusCode(201);
        recover(code, THIRD_PIN).statusCode(401);
        changePin(StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN).statusCode(200)
                .body("recoveryCode", matchesPattern(CODE));
    }

    @Test
    void heMakesANewCodeHimselfWithHisPin() throws SQLException {
        Map<String, Object> session = firstSignIn();
        String access = (String) session.get("accessToken");
        newCode(access, "111999").statusCode(401).body("error", equalTo("invalid_credentials"));
        String fresh = newCode(access, ViewerFixture.NEW_PIN).statusCode(200)
                .body("recoveryCode", matchesPattern(CODE)).extract().path("recoveryCode");
        recover((String) session.get("recoveryCode"), THIRD_PIN).statusCode(401);
        assertEquals("1", one("SELECT count(*) FROM recovery_code WHERE user_id = ? AND used_at IS NULL"));
        assertEquals("1", one("""
                SELECT count(*) FROM auth_audit WHERE user_id = ? AND event_type = 'OWNER_NEW_RECOVERY_CODE'
                  AND shop_id IS NULL"""));
        recover(fresh, THIRD_PIN).statusCode(200);
    }

    @Test
    void aWrongCodeCountsAndALockedPinDoesNotStopTheRightOne() {
        String code = (String) firstSignIn().get("recoveryCode");
        for (int i = 0; i < 5; i++) {
            recover("AAAA-BBBB-CCCC", THIRD_PIN).statusCode(401);
        }
        login(ViewerFixture.NEW_PIN).statusCode(401); // locked, as an owner would be
        recover(code, THIRD_PIN).statusCode(200);
        login(THIRD_PIN).statusCode(200);
    }

    /** The owner of the account sees no code in any reply about the viewer. */
    @Test
    void theOwnerNeverSeesTheCode() {
        String code = (String) firstSignIn().get("recoveryCode");
        for (String path : List.of("/v1/viewers", "/v1/viewer-events", "/v1/devices")) {
            String reply = ViewersTest.owner(owner.access()).get(path).then().statusCode(200).extract().asString();
            assertEquals(-1, reply.indexOf(code), path);
            assertEquals(-1, reply.toLowerCase().indexOf("recovery"), path);
        }
        ViewersTest.call(owner.access(), id, "/reset-pin").statusCode(204).body(equalTo(""));
        client.login(owner.phone, AuthClient.PIN, owner.deviceId).statusCode(200)
                .body("recoveryCode", nullValue()).body("needsRecoveryCode", equalTo(false));
    }

    private Map<String, Object> firstSignIn() {
        return changePin(StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN).statusCode(200)
                .body("recoveryCode", matchesPattern(CODE)).extract().jsonPath().getMap("");
    }

    private void resetPin() {
        ViewersTest.call(owner.access(), id, "/reset-pin").statusCode(204);
    }

    private ValidatableResponse login(String pin) {
        return ViewerFixture.login(client, phone, pin, device, ViewerFixture.KNOWN_ROLES);
    }

    private ValidatableResponse changePin(String pin, String newPin) {
        return ViewerFixture.changePin(client, phone, pin, newPin, device, ViewerFixture.KNOWN_ROLES);
    }

    private ValidatableResponse recover(String code, String newPin) {
        return ViewerFixture.recover(client, phone, code, newPin, device, ViewerFixture.KNOWN_ROLES);
    }

    private ValidatableResponse newCode(String access, String pin) {
        return client.req().auth().oauth2(access).body(Map.of("pin", pin)).post("/v1/auth/new-recovery-code").then();
    }

    private String one(String sql) throws SQLException {
        try (Connection c = database.getConnection()) {
            return Sql.one(c, sql, rs -> rs.getString(1), UUID.fromString(id));
        }
    }
}
