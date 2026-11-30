package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class AbuseLimitsTest {

    final AuthClient client = new AuthClient();
    MovableClock clock;

    @BeforeEach
    void clock() {
        clock = MovableClock.install();
    }

    @Test
    void fiveWrongPinsLockTheUserFor15MinutesThenTheRightPinWorks() {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 5; i++) {
            client.login(o.phone, "111111", o.deviceId).statusCode(401).body("error", equalTo("invalid_credentials"));
        }
        // Locked: even the right PIN gets the same generic answer.
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(401).body("error", equalTo("invalid_credentials"));
        clock.advance(Duration.ofMinutes(14));
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(401);
        clock.advance(Duration.ofMinutes(1));
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);
    }

    @Test
    void aRightPinResetsTheCount() {
        AuthClient.Owner o = client.newOwner();
        for (int i = 0; i < 4; i++) {
            client.login(o.phone, "111111", o.deviceId).statusCode(401);
        }
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);
        clock.advance(Duration.ofMinutes(15)); // a new per-phone rate window; the PIN count is not time-based
        for (int i = 0; i < 4; i++) {
            client.login(o.phone, "111111", o.deviceId).statusCode(401);
        }
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(200);
    }

    @Test
    void perPhoneLimitAppliesToUnknownPhonesToo() {
        String phone = AuthClient.newPhone();
        for (int i = 0; i < 10; i++) {
            new AuthClient().login(phone, AuthClient.PIN, UUID.randomUUID()).statusCode(401);
        }
        new AuthClient().login(phone, AuthClient.PIN, UUID.randomUUID())
                .statusCode(429).body("error", equalTo("too_many_attempts"));
        clock.advance(Duration.ofMinutes(15));
        new AuthClient().login(phone, AuthClient.PIN, UUID.randomUUID()).statusCode(401);
    }

    @Test
    void perIpLimitCoversLoginRegisterAndRecover() {
        for (int i = 0; i < 20; i++) {
            client.login("x", AuthClient.PIN, UUID.randomUUID()).statusCode(400);
            client.register("x", AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID()).statusCode(400);
            client.recover("x", "AAAA-AAAA-AAAA", AuthClient.PIN, UUID.randomUUID()).statusCode(400);
        }
        client.login(AuthClient.newPhone(), AuthClient.PIN, UUID.randomUUID()).statusCode(429);
        new AuthClient().login("x", AuthClient.PIN, UUID.randomUUID()).statusCode(400);
    }
}
