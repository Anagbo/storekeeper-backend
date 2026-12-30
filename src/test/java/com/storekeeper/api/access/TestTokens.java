package com.storekeeper.api.access;

import com.storekeeper.api.auth.AccessTokens;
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
 * Bearer tokens for tests, made by the app's own signer ({@link AccessTokens}), so tests
 * see exactly the tokens sign-in issues. In dev and test the smallrye-jwt extension makes
 * an in-memory key pair, so no key is ever written.
 *
 * <p>Sync is refused for a shop that was never registered or that the user is no member of, so
 * these helpers also make sure the user, the shops and the memberships exist, as registration
 * would. Use {@link #unregistered} for a token with nothing in the database, and
 * {@link #withRawRole} for a token the
 * signer would never make.
 */
public final class TestTokens {

    /** The user behind {@link #owner}: the {@code actorId} of every fixture in contract/. */
    public static final UUID OWNER = UUID.fromString("0193a8c0-0000-7000-8000-0000000000c1");

    private TestTokens() {
    }

    public static String owner(UUID... shopIds) {
        return token(OWNER, Role.OWNER, shopIds);
    }

    public static String salesperson(UUID... shopIds) {
        return token(UUID.randomUUID(), Role.SALESPERSON, shopIds);
    }

    public static String token(UUID userId, Role role, UUID... shopIds) {
        register(userId, role, shopIds);
        return unregistered(userId, role, shopIds);
    }

    public static String unregistered(UUID userId, Role role, UUID... shopIds) {
        return AccessTokens.signToken(userId, role, List.of(shopIds), UUID.randomUUID()).token();
    }

    /** Signed with the right key but with a role string of the caller's choosing. */
    public static String withRawRole(UUID userId, String role, UUID... shopIds) {
        return Jwt.issuer("storekeeper")
                .subject(userId.toString())
                .claim("userId", userId.toString())
                .claim("role", role)
                .claim("shopIds", Arrays.stream(shopIds).map(UUID::toString).toList())
                .claim("deviceId", UUID.randomUUID().toString())
                .expiresIn(Duration.ofMinutes(15))
                .sign();
    }

    private static void register(UUID userId, Role role, UUID... shopIds) {
        AgroalDataSource ds = Arc.container().instance(AgroalDataSource.class).get();
        try (Connection c = ds.getConnection()) {
            run(c, "INSERT INTO app_user (id, phone, pin_hash, role) VALUES (?, ?, 'x', ?) ON CONFLICT DO NOTHING",
                    userId, "test-" + userId, role.claim());
            for (UUID id : shopIds) {
                run(c, "INSERT INTO shop (id, name, country) VALUES (?, 'Test shop', 'GH') ON CONFLICT DO NOTHING", id);
                run(c, """
                        INSERT INTO membership (user_id, shop_id, role) VALUES (?, ?, ?)
                        ON CONFLICT (user_id, shop_id) DO NOTHING""", userId, id, role.claim());
                if (role == Role.VIEWER) {
                    // The viewer of the shop's owner, when it has one already; one link, whatever the shops.
                    run(c, """
                            INSERT INTO viewer_link (id, owner_id, viewer_id, added_at, added_by)
                            SELECT gen_random_uuid(), o.user_id, ?, now(), o.user_id FROM membership o
                            WHERE o.shop_id = ? AND o.role = 'owner' LIMIT 1 ON CONFLICT DO NOTHING""", userId, id);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void run(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
