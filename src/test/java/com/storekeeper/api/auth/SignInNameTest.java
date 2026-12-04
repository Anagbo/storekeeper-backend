package com.storekeeper.api.auth;

import static com.storekeeper.api.auth.StaffEndpointsTest.remove;
import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Sign-in and refresh replies carry the person's display name. */
@QuarkusTest
class SignInNameTest {

    final AuthClient client = new AuthClient();

    /** Signs in, refreshes, and checks both replies carry {@code name}. */
    void signInAndRefresh(String phone, String pin, UUID device, String name) {
        String refresh = client.login(phone, pin, device).statusCode(200).body("name", equalTo(name))
                .extract().path("refreshToken");
        client.refresh(refresh, device).statusCode(200).body("name", equalTo(name));
        // The grace window (the rotated token again, from the same device) answers the same.
        client.refresh(refresh, device).statusCode(200).body("name", equalTo(name));
    }

    @Test
    void anOwnerGetsTheirName() {
        String phone = AuthClient.newPhone();
        UUID device = UUID.randomUUID();
        client.register(phone, AuthClient.PIN, UUID.randomUUID(), device)
                .statusCode(201).body("name", equalTo("Ama"));
        signInAndRefresh(phone, AuthClient.PIN, device, "Ama");
    }

    @Test
    void aSalespersonGetsTheirNameNotTheOwners() {
        StaffFixture s = StaffFixture.create(client);
        client.refresh(s.refresh, s.deviceId).statusCode(200).body("name", equalTo("Kofi"));
        signInAndRefresh(s.phone, StaffFixture.NEW_PIN, s.deviceId, "Kofi");
    }

    @Test
    void aSalespersonAddedAgainGetsTheNewName() {
        StaffFixture s = StaffFixture.create(client);
        remove(s.owner.access(), s.owner.shopId, s.userId).statusCode(204);
        ReinstateStaffTest.add(s.owner.access(), s.owner.shopId, "Kofi Mensah", s.phone).statusCode(201);
        client.changePin(s.phone, ReinstateStaffTest.AGAIN_PIN, ReinstateStaffTest.LAST_PIN, s.deviceId)
                .statusCode(200).body("name", equalTo("Kofi Mensah"));
        signInAndRefresh(s.phone, ReinstateStaffTest.LAST_PIN, s.deviceId, "Kofi Mensah");
    }
}
