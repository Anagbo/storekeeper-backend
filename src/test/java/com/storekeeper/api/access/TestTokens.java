package com.storekeeper.api.access;

import io.agroal.api.AgroalDataSource;
import io.quarkus.arc.Arc;
import io.smallrye.jwt.build.Jwt;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Signs bearer tokens for tests. In dev and test mode the smallrye-jwt extension
 * makes an in-memory key pair (signing and verifying), so no key is ever written.
 *
 * <p>A push is refused for a shop that was never registered, so these helpers also
 * make sure the named shops exist, as registration would. Use {@link #unregistered}
 * for a token whose shops are not in the database.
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
        registerShops(shopIds);
        return unregistered(userId, role, shopIds);
    }

    public static String unregistered(UUID userId, String role, UUID... shopIds) {
        List<String> shops = Arrays.stream(shopIds).map(UUID::toString).toList();
        return Jwt.issuer(ISSUER)
                .subject(userId.toString())
                .claim("userId", userId.toString())
                .claim("role", role)
                .claim("shopIds", shops)
                .expiresIn(Duration.ofMinutes(15))
                .sign();
    }

    private static void registerShops(UUID... shopIds) {
        AgroalDataSource ds = Arc.container().instance(AgroalDataSource.class).get();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO shop (id, name, country) VALUES (?, 'Test shop', 'GH') ON CONFLICT (id) DO NOTHING")) {
            for (UUID id : shopIds) {
                ps.setObject(1, id);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
