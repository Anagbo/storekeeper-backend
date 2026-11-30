package com.storekeeper.api.auth;

import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;

/**
 * The time used for sign-in rules: refresh-token lifetimes, lockouts and rate-limit
 * windows. A bean so tests can move it. The access token's own expiry uses the
 * system clock, because the JWT verifier checks it against the system clock.
 */
@ApplicationScoped
public class AuthClock {

    public Instant now() {
        return Instant.now();
    }
}
