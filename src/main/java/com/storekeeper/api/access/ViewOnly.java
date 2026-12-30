package com.storekeeper.api.access;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.Set;
import org.jboss.resteasy.reactive.server.ServerRequestFilter;

/**
 * A {@link Role#VIEWER} changes nothing: every request with a viewer's token that is not a read is
 * 403 {@code view_only}, whatever the endpoint. It refuses by default and runs before the endpoint is
 * looked up, so one added later is closed too; what a viewer may call is only {@link #ALLOWED}.
 *
 * <p>Sign-in, PIN change, refresh, sign-out and recovery are on that list: each proves itself in
 * another way than a token, and must work for a viewer also when his app sends one with it.
 * Registration is not: nobody registers a shop while signed in as a viewer.
 *
 * <p>Push checks again itself ({@link #refuseViewer}), so a mistake here alone stores nothing.
 */
@ApplicationScoped
public class ViewOnly {

    /** 403: the person may see and not change. */
    public static final String CODE = "view_only";

    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    /** The only paths a viewer may call with another method; each decides for the role itself. */
    static final Set<String> ALLOWED = Set.of("/v1/auth/login", "/v1/auth/change-pin", "/v1/auth/refresh",
            "/v1/auth/logout", "/v1/auth/recover-owner-pin", "/v1/auth/new-recovery-code");

    @Inject
    CallerSource callers;

    /** Null lets the request go on. The path is compared as it was sent, not decoded. */
    @ServerRequestFilter(preMatching = true)
    public Response refuseChanges(ContainerRequestContext request) {
        if (READS.contains(request.getMethod()) || callers.tokenRole().orElse(null) != Role.VIEWER) {
            return null;
        }
        return ALLOWED.contains(request.getUriInfo().getRequestUri().getRawPath()) ? null : response();
    }

    /** 403 {@code view_only} for a viewer; for an endpoint that must refuse them by itself. */
    public static void refuseViewer(Caller caller) {
        boolean refused = switch (caller.role()) {
            case OWNER, SALESPERSON -> false;
            case VIEWER -> true;
        };
        if (refused) {
            throw new WebApplicationException(CODE, response());
        }
    }

    private static Response response() {
        return Response.status(403).type(MediaType.APPLICATION_JSON).entity(Map.of("error", CODE)).build();
    }
}
