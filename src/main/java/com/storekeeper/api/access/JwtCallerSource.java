package com.storekeeper.api.access;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.json.JsonArray;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import jakarta.ws.rs.NotAuthorizedException;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * Reads the caller from the verified bearer token (signed by
 * {@link com.storekeeper.api.auth.AccessTokens}): claims userId, role, shopIds, deviceId.
 * A token missing any of them is 401.
 */
@RequestScoped
public class JwtCallerSource implements CallerSource {

    @Inject
    JsonWebToken jwt;

    @Override
    public Caller current() {
        if (jwt == null || jwt.getRawToken() == null) {
            throw unauthorized();
        }
        try {
            UUID userId = UUID.fromString(stringClaim("userId"));
            Role role = Role.fromClaim(stringClaim("role")).orElseThrow(JwtCallerSource::unauthorized);
            UUID deviceId = UUID.fromString(stringClaim("deviceId"));
            return new Caller(userId, role, shopIds(jwt.getClaim("shopIds")), deviceId);
        } catch (IllegalArgumentException | ClassCastException e) {
            throw unauthorized();
        }
    }

    private String stringClaim(String name) {
        Object v = jwt.getClaim(name);
        if (v instanceof JsonString s) {
            return s.getString();
        }
        if (v instanceof String s) {
            return s;
        }
        throw unauthorized();
    }

    private static Set<UUID> shopIds(Object claim) {
        Set<UUID> out = new HashSet<>();
        if (claim instanceof JsonArray arr) {
            for (JsonValue v : arr) {
                out.add(UUID.fromString(((JsonString) v).getString()));
            }
        } else if (claim instanceof Collection<?> c) {
            for (Object v : c) {
                out.add(UUID.fromString(v instanceof JsonString s ? s.getString() : v.toString()));
            }
        } else if (claim != null) {
            throw unauthorized();
        }
        return out;
    }

    private static NotAuthorizedException unauthorized() {
        return new NotAuthorizedException("Bearer");
    }
}
