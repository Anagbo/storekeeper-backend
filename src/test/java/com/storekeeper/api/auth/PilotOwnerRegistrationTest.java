package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Audit S-1 and S-5: during the pilot only owner numbers on PILOT_OWNER_PHONES may register a shop.
 * Anyone else gets exactly the answer of a taken number. Salespersons are added by owners as before,
 * at most 30 per hour per shop.
 */
@QuarkusTest
@TestProfile(PilotOwnerRegistrationTest.PilotList.class)
class PilotOwnerRegistrationTest {

    /** As an owner would write it in the environment: spaces, one local-form number, one typo. */
    static final String LIST = "+233 24 100 0001, +233241000002,+233 24 100 0003 ,+233241000004,"
            + " 024 100 0005, +233241000006,+233241000007,+233241000008,+233241000009, not-a-phone";

    public static class PilotList implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("pilot.owner-phones", LIST, "storekeeper.registration.open-without-allowlist", "false");
        }
    }

    @Inject
    AgroalDataSource dataSource;

    final AuthClient client = new AuthClient();

    @Test
    void aListedOwnerRegisters() {
        client.register("+233241000001", AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(201).body("role", equalTo("owner"));
    }

    @Test
    void aNumberOffTheListGetsExactlyTheAnswerOfATakenNumberAndNothingIsStored() throws SQLException {
        String listed = "+233241000002";
        client.register(listed, AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID()).statusCode(201);
        ExtractableResponse<Response> taken = new AuthClient()
                .register(listed, AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(409).body("error", equalTo("registration_failed")).extract();

        String stranger = AuthClient.newPhone();
        UUID strangerShop = UUID.randomUUID();
        ExtractableResponse<Response> refused = new AuthClient()
                .register(stranger, AuthClient.PIN, strangerShop, UUID.randomUUID())
                .statusCode(409).extract();
        assertEquals(taken.asString(), refused.asString());
        assertEquals(taken.contentType(), refused.contentType());
        assertEquals(0, count("SELECT count(*) FROM app_user WHERE phone = ?", stranger));
        assertEquals(0, count("SELECT count(*) FROM shop WHERE id = ?", strangerShop));
    }

    @Test
    void aRefusedNumberCostsAPinHashLikeATakenOne() {
        SecretHash.burn("000000");
        long start = System.nanoTime();
        SecretHash.burn("000000");
        long hash = System.nanoTime() - start;
        start = System.nanoTime();
        new AuthClient().register(AuthClient.newPhone(), AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(409);
        long refused = System.nanoTime() - start;
        assertTrue(refused >= hash / 2, "refused in " + refused / 1_000_000 + " ms, a hash takes "
                + hash / 1_000_000 + " ms");
    }

    @Test
    void numbersAreComparedInTheFormTheAppSends() {
        // Listed with spaces; the app sends +233 and no spaces.
        client.register("+233241000003", AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID()).statusCode(201);
        // Spaces and dashes in the request are dropped as for every sign-in.
        new AuthClient().register("+233 24-100 0004", AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(201);
        // Listed in the local 0 form: the app's +233 form is not that number, so it stays closed.
        new AuthClient().register("+233241000005", AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID())
                .statusCode(409).body("error", equalTo("registration_failed"));
    }

    /** Reconnect after a server reset: the phone registers its own shop id and user id again, then restores. */
    @Test
    void aListedOwnerReconnectsAfterAResetAndRestores() {
        UUID userId = UUID.randomUUID(); // the id the phone already wrote as actorId
        UUID shop = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        String access = client.register("+233241000006", AuthClient.PIN, userId.toString(), shop, device)
                .statusCode(201).extract().path("accessToken");
        UUID event = UUID.randomUUID();
        String formerSeller = UUID.randomUUID().toString();
        String batch = """
                {"deviceId":"%s","batchId":"%s","shopId":"%s","restore":true,"things":[],"events":[
                 {"id":"%s","shopId":"%s","deviceId":"%s","actorId":"%s","type":"payment","v":1,
                  "createdAt":1796025600000,"payload":{"amountPesewas":500,"signedAmountPesewas":-500}}]}"""
                .formatted(device, UUID.randomUUID(), shop, event, shop, device, formerSeller);
        given().auth().oauth2(access).contentType(ContentType.JSON).body(batch).post("/v1/sync/push")
                .then().statusCode(200).body("acceptedIds", contains(event.toString()));
    }

    @Test
    void salespersonsNeedNotBeOnTheList() {
        AuthClient.Owner owner = owner("+233241000007");
        String phone = AuthClient.newPhone();
        addStaff(owner, phone).statusCode(201);
        client.changePin(phone, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, UUID.randomUUID()).statusCode(200);
    }

    @Test
    void anOwnerAddsAtMost30SalespersonsPerHourPerShop() throws SQLException {
        MovableClock clock = MovableClock.install();
        AuthClient.Owner owner = owner("+233241000008");
        for (int i = 0; i < 30; i++) {
            addStaff(owner, AuthClient.newPhone()).statusCode(201);
        }
        String thirtyFirst = AuthClient.newPhone();
        addStaff(owner, thirtyFirst).statusCode(429).body("error", equalTo("too_many_attempts"));
        assertEquals(0, count("SELECT count(*) FROM app_user WHERE phone = ?", thirtyFirst));

        // Another owner's shop has its own count.
        addStaff(owner("+233241000009"), AuthClient.newPhone()).statusCode(201);

        clock.advance(Duration.ofHours(1));
        addStaff(owner, thirtyFirst).statusCode(201);
    }

    AuthClient.Owner owner(String phone) {
        AuthClient.Owner o = new AuthClient.Owner(phone, UUID.randomUUID(), UUID.randomUUID());
        o.session = new AuthClient().register(phone, AuthClient.PIN, o.shopId, o.deviceId)
                .statusCode(201).extract().jsonPath().getMap("");
        return o;
    }

    static io.restassured.response.ValidatableResponse addStaff(AuthClient.Owner owner, String phone) {
        return given().auth().oauth2(owner.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", phone, "tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + owner.shopId + "/staff").then();
    }

    long count(String sql, Object param) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
