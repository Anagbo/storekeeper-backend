package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class JwtKeysCheckTest {

    @Test
    void bothKeyLocationsAreRequired() {
        assertEquals(JwtKeysCheck.REQUIRED, JwtKeysCheck.missing(n -> Optional.empty()));
        assertEquals(List.of("JWT_PUBLIC_KEY_LOCATION"), JwtKeysCheck.missing(
                n -> Optional.ofNullable(Map.of("JWT_PRIVATE_KEY_LOCATION", "/keys/private.pem",
                        "JWT_PUBLIC_KEY_LOCATION", " ").get(n))));
        assertEquals(List.of(), JwtKeysCheck.missing(n -> Optional.of("/keys/" + n + ".pem")));
    }
}
