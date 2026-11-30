package com.storekeeper.api.auth;

import io.quarkus.test.junit.QuarkusMock;
import java.time.Duration;
import java.time.Instant;

/** An {@link AuthClock} a test can move forward. Installed for one test with {@link #install()}. */
class MovableClock extends AuthClock {

    private Instant now = Instant.now();

    static MovableClock install() {
        MovableClock c = new MovableClock();
        QuarkusMock.installMockForType(c, AuthClock.class);
        return c;
    }

    void advance(Duration d) {
        now = now.plus(d);
    }

    @Override
    public Instant now() {
        return now;
    }
}
