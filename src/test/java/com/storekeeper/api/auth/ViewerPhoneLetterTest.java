package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A viewer makes no receipt and no invoice: his sign-in uses up no phone letter and names none. */
@QuarkusTest
class ViewerPhoneLetterTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    @Test
    void aViewersPhoneGetsNoLetterInAnyReplyAndUsesNoneUp() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        noLetter(ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.deviceId, ViewerFixture.KNOWN_ROLES), 2);
        String refresh = noLetter(ViewerFixture.changePin(client, v.phone, ViewerFixture.PIN, ViewerFixture.NEW_PIN,
                v.deviceId, ViewerFixture.KNOWN_ROLES), 2).extract().path("refreshToken");
        noLetter(client.refresh(refresh, v.deviceId), 2);
        assertEquals(List.of(), letters(v.deviceId));
        // The owner's phone has A; the next phone that sells gets B, not C.
        signInStaff(v, UUID.randomUUID()).body("shops.phoneLetter", equalTo(List.of("B")));
    }

    /** The phone's letter belongs to who sells on it: the viewer does not see it, take it over or free it. */
    @Test
    void aLetterThePhoneAlreadyHasStaysAndTheViewerStillGetsNone() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        UUID till = UUID.randomUUID();
        String staffRefresh = signInStaff(v, till).body("shops.phoneLetter", equalTo(List.of("B")))
                .extract().path("refreshToken");

        noLetter(ViewerFixture.login(client, v.phone, ViewerFixture.PIN, till, ViewerFixture.KNOWN_ROLES), 2);
        noLetter(ViewerFixture.login(client, v.phone, ViewerFixture.PIN, v.owner.deviceId, ViewerFixture.KNOWN_ROLES), 2);

        assertEquals(List.of("B"), letters(till));
        signInStaff(v, UUID.randomUUID()).body("shops.phoneLetter", equalTo(List.of("C"))); // B is not given away
        client.refresh(staffRefresh, till).statusCode(200).body("shops.phoneLetter", equalTo(List.of("B")));
        client.login(v.owner.phone, AuthClient.PIN, v.owner.deviceId).statusCode(200)
                .body("shops.phoneLetter", everyItem(equalTo("A")));
    }

    @Test
    void anOwnerOrSalespersonWhoSignsInLaterOnAViewersPhoneGetsTheirLetter() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        signInStaff(v, v.deviceId).body("shops.phoneLetter", equalTo(List.of("B")));
        assertEquals(List.of("B"), letters(v.deviceId));
        // The owner on the same phone: B in the first shop, as for any account; the next free one in the second.
        client.login(v.owner.phone, AuthClient.PIN, v.deviceId).statusCode(200)
                .body("shops.phoneLetter", everyItem(equalTo("B")));
        noLetter(client.refresh(v.refresh(), v.deviceId), 2);
    }

    /** The field is there and null, for every shop; the shop's code is there as for everyone. */
    private static ValidatableResponse noLetter(ValidatableResponse reply, int shops) {
        return reply.statusCode(200).body("role", equalTo("viewer")).body("shops", hasSize(shops))
                .body("shops", everyItem(hasKey("phoneLetter")))
                .body("shops.phoneLetter", everyItem(nullValue()))
                .body("shops.shopCode", everyItem(notNullValue()));
    }

    /** A new salesperson of the first shop chooses their PIN on this phone, which signs them in. */
    private ValidatableResponse signInStaff(ViewerFixture v, UUID deviceId) {
        String phone = AuthClient.newPhone();
        PlansAuthTest.addStaff(v.owner, v.owner.shopId, phone).statusCode(201);
        return client.changePin(phone, StaffFixture.TEMP_PIN, StaffFixture.NEW_PIN, deviceId).statusCode(200);
    }

    private List<String> letters(UUID deviceId) throws SQLException {
        try (Connection c = database.getConnection()) {
            return Sql.list(c, "SELECT letter FROM phone_letter WHERE device_id = ? ORDER BY letter",
                    rs -> rs.getString(1), deviceId);
        }
    }
}
