package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.quarkus.test.junit.QuarkusTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class RecoveryTest {

    final AuthClient client = new AuthClient();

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
