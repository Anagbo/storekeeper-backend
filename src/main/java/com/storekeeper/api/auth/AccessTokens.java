package com.storekeeper.api.auth;

import com.storekeeper.api.access.Role;
import io.smallrye.jwt.build.Jwt;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Signs access tokens (JWT, RS256). Claims: {@code userId}, {@code role},
 * {@code shopIds}, {@code deviceId}. Lifetime {@link #TTL}.
 *
 * <p>Keys: in dev and test the smallrye-jwt extension makes an in-memory key pair;
 * in prod {@code smallrye.jwt.sign.key.location} and {@code mp.jwt.verify.publickey.location}
 * come from {@code JWT_PRIVATE_KEY_LOCATION} and {@code JWT_PUBLIC_KEY_LOCATION}.
 */
@ApplicationScoped
public class AccessTokens {

    public static final Duration TTL = Duration.ofMinutes(15);

    public record Signed(String token, Instant expiresAt) {
    }

    public Signed sign(UUID userId, Role role, Collection<UUID> shopIds, UUID deviceId) {
        return signToken(userId, role, shopIds, deviceId);
    }

    /** The one place a token is made; tests use it too, so they see real tokens. */
    public static Signed signToken(UUID userId, Role role, Collection<UUID> shopIds, UUID deviceId) {
        Instant now = Instant.now();
        Instant exp = now.plus(TTL);
        String token = Jwt.issuer(issuer())
                .subject(userId.toString())
                .claim("userId", userId.toString())
                .claim("role", role.claim())
                .claim("shopIds", shopIds.stream().map(UUID::toString).sorted().toList())
                .claim("deviceId", deviceId.toString())
                .issuedAt(now)
                .expiresAt(exp)
                .sign();
        return new Signed(token, exp);
    }

    private static String issuer() {
        return ConfigProvider.getConfig().getOptionalValue("mp.jwt.verify.issuer", String.class).orElse("storekeeper");
    }
}
