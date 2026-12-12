package com.storekeeper.api;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;

/**
 * 503 {@code {"error": "busy"}} with {@code Retry-After: 2} (audit S-3): the server refused this call
 * for now instead of making it wait, and changed nothing. The caller tries again in a moment; it is
 * never a reason to sign out or to give up on a record.
 */
public final class Busy extends WebApplicationException {

    public static final String CODE = "busy";
    public static final int RETRY_AFTER_SECONDS = 2;

    public Busy() {
        super(CODE, Response.status(503).header("Retry-After", RETRY_AFTER_SECONDS)
                .type(MediaType.APPLICATION_JSON).entity(Map.of("error", CODE)).build());
    }
}
