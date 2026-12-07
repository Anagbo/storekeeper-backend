package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GET /v1/devices leaves out phones not seen for 30 days. The last seen time is set by hand: with
 * today's token lifetimes a phone that old has no live sign-in left on its own.
 */
@QuarkusTest
class OldDevicesTest {

    final AuthClient client = new AuthClient();
    MovableClock clock;

    @Inject
    AgroalDataSource dataSource;

    @BeforeEach
    void freeze() {
        clock = MovableClock.install();
    }

    @Test
    void anOldPhoneWithNoSignInIsHiddenUnlessAskedFor() {
        StaffFixture s = StaffFixture.create(client);
        client.logout(s.refresh).statusCode(204);
        seen(s.deviceId, Duration.ofDays(31));

        assertEquals(Set.of(s.owner.deviceId.toString()), listed(s.owner, null));
        assertEquals(Set.of(s.owner.deviceId.toString()), listed(s.owner, false));
        assertEquals(Set.of(s.owner.deviceId.toString(), s.deviceId.toString()), listed(s.owner, true));
    }

    @Test
    void aPhoneSeenWithinThirtyDaysIsListed() {
        StaffFixture s = StaffFixture.create(client);
        client.logout(s.refresh).statusCode(204);
        seen(s.deviceId, Duration.ofDays(30).minusMinutes(1));

        assertEquals(Set.of(s.owner.deviceId.toString(), s.deviceId.toString()), listed(s.owner, null));
    }

    @Test
    void anOldPhoneWithALiveSignInIsListed() {
        StaffFixture s = StaffFixture.create(client);
        seen(s.deviceId, Duration.ofDays(31));

        assertEquals(Set.of(s.owner.deviceId.toString(), s.deviceId.toString()), listed(s.owner, null));
    }

    @Test
    void anExpiredSignInDoesNotKeepAPhoneListed() {
        StaffFixture s = StaffFixture.create(client);
        clock.advance(Duration.ofDays(31)); // past the salesperson's 14 idle days and the owner's 30
        String owner = client.login(s.owner.phone, AuthClient.PIN, s.owner.deviceId)
                .statusCode(200).extract().path("accessToken");

        assertEquals(Set.of(s.owner.deviceId.toString()), ids(owner, null));
    }

    @Test
    void theCallersOwnPhoneIsAlwaysListed() {
        AuthClient.Owner o = client.newOwner();
        client.logout(o.refresh()).statusCode(204); // no live sign-in; the access token still works
        seen(o.deviceId, Duration.ofDays(400));

        assertEquals(Set.of(o.deviceId.toString()), listed(o, null));
    }

    @Test
    void aHiddenPhoneCanStillBeRemoved() {
        StaffFixture s = StaffFixture.create(client);
        client.logout(s.refresh).statusCode(204);
        seen(s.deviceId, Duration.ofDays(31));

        given().auth().oauth2(s.owner.access()).post("/v1/devices/" + s.deviceId + "/remove")
                .then().statusCode(204);
        // Removed phones stay off the full list too.
        assertEquals(Set.of(s.owner.deviceId.toString()), listed(s.owner, true));
    }

    private Set<String> listed(AuthClient.Owner o, Boolean includeOld) {
        return ids(o.access(), includeOld);
    }

    private static Set<String> ids(String access, Boolean includeOld) {
        var request = given().auth().oauth2(access);
        if (includeOld != null) {
            request = request.queryParam("includeOld", includeOld);
        }
        List<String> ids = request.get("/v1/devices").then().statusCode(200).extract().jsonPath().getList("id");
        return Set.copyOf(ids);
    }

    /** Sets the phone's last seen time to {@code ago} before now. */
    private void seen(UUID deviceId, Duration ago) {
        Instant at = clock.now().minus(ago);
        try (Connection c = dataSource.getConnection()) {
            assertEquals(1, Sql.update(c, "UPDATE device SET last_seen_at = ? WHERE id = ?", at, deviceId));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
