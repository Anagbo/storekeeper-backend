package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Audit S-6: weak chosen PINs are refused (400 pin_too_weak); ordinary ones and existing accounts work. */
@QuarkusTest
class WeakPinsTest {

    final AuthClient client = new AuthClient();

    @Test
    void everyRuleCatchesItsPins() {
        for (String pin : List.of("000000", "777777", "123456", "345678", "567890", "890123", "654321", "210987",
                "121212", "454545", "123123", "908908", "112233", "520520", "159753", "007007", "202020")) {
            assertTrue(WeakPins.isWeak(pin), pin);
        }
    }

    @Test
    void ordinaryPinsPass() {
        for (String pin : List.of("482913", "305718", "860241", "715284", "482910", "135790", "246810", "918273")) {
            assertFalse(WeakPins.isWeak(pin), pin);
        }
    }

    @Test
    void theContractFixtureOfChangePin() throws Exception {
        JsonNode f = AuthContractTest.load("errors/pin_too_weak.json");
        assertEquals("pin_too_weak", f.get("response").get("error").asText());
        assertEquals(400, f.get("status").asInt());
        assertTrue(WeakPins.isWeak(f.get("request").get("newPin").asText()));
    }

    @Test
    void registrationRefusesAWeakPinAndStoresNothing() {
        String phone = AuthClient.newPhone();
        client.register(phone, "123456", UUID.randomUUID(), UUID.randomUUID()).statusCode(400)
                .body("error", equalTo("pin_too_weak"));
        client.register(phone, AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID()).statusCode(201);
    }

    @Test
    void changePinRefusesAWeakNewPinAndTheOldOneStillWorks() {
        AuthClient.Owner o = client.newOwner();
        for (String weak : List.of("000000", "121212", "654321")) {
            client.changePin(o.phone, AuthClient.PIN, weak, UUID.randomUUID()).statusCode(400)
                    .body("error", equalTo("pin_too_weak"));
        }
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);
        client.changePin(o.phone, AuthClient.PIN, "860241", o.deviceId).statusCode(200);
    }

    @Test
    void recoveryRefusesAWeakNewPin() {
        AuthClient.Owner o = client.newOwner();
        String code = (String) o.session.get("recoveryCode");
        client.recover(o.phone, code, "111111", o.deviceId).statusCode(400).body("error", equalTo("pin_too_weak"));
        // The code was not used up by the refusal.
        client.recover(o.phone, code, "715284", o.deviceId).statusCode(200);
    }
}
