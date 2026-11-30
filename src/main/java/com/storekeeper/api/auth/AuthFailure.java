package com.storekeeper.api.auth;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;

/**
 * A refused sign-in action, sent as {@code {"error": code}}. Sign-in services are
 * {@code @Transactional(dontRollbackOn = AuthFailure.class)}, so counters and
 * revocations written before the failure are kept.
 */
public class AuthFailure extends WebApplicationException {

    /** Unknown phone, wrong PIN, locked or disabled user: always the same answer. */
    public static final String INVALID_CREDENTIALS = "invalid_credentials";

    public AuthFailure(int status, String code) {
        super(code, Response.status(status).type(MediaType.APPLICATION_JSON).entity(Map.of("error", code)).build());
    }

    public static AuthFailure invalidCredentials() {
        return new AuthFailure(401, INVALID_CREDENTIALS);
    }

    public static AuthFailure invalidRefresh() {
        return new AuthFailure(401, "invalid_refresh");
    }

    public static AuthFailure invalid(String what) {
        return new AuthFailure(400, "invalid_" + what);
    }
}
