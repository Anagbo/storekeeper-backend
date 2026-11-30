package com.storekeeper.api.access;

import io.smallrye.jwt.build.Jwt;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Signs bearer tokens for tests. In dev and test mode the smallrye-jwt extension
 * makes an in-memory key pair (signing and verifying), so no key is ever written.
 */
public final class TestTokens {

    public static final String ISSUER = "storekeeper";

    private TestTokens() {
    }

    public static String owner(UUID... shopIds) {
        return token(UUID.randomUUID(), "owner", shopIds);
    }

    public static String salesperson(UUID... shopIds) {
        return token(UUID.randomUUID(), "salesperson", shopIds);
    }

    public static String token(UUID userId, String role, UUID... shopIds) {
        List<String> shops = Arrays.stream(shopIds).map(UUID::toString).toList();
        return Jwt.issuer(ISSUER)
                .subject(userId.toString())
                .claim("userId", userId.toString())
                .claim("role", role)
                .claim("shopIds", shops)
                .expiresIn(Duration.ofMinutes(15))
                .sign();
    }
}
