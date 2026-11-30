package com.storekeeper.api.access;

import io.quarkus.security.AuthenticationCompletionException;
import io.quarkus.security.AuthenticationFailedException;
import io.quarkus.security.UnauthorizedException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/**
 * Gives the bearer-token refusals the same {@code {"error": code}} body as every other error:
 * a missing, expired, tampered or incomplete token is 401 {@code unauthorized}; a token whose role
 * or shops do not allow the call is 403 {@code forbidden}. Nothing from the token or the
 * exception is echoed or logged.
 */
public class AccessErrors {

    public static final String UNAUTHORIZED = "unauthorized";
    public static final String FORBIDDEN = "forbidden";

    @ServerExceptionMapper({UnauthorizedException.class, AuthenticationFailedException.class,
            AuthenticationCompletionException.class, NotAuthorizedException.class})
    public Response unauthorized() {
        return Response.status(401).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .type(MediaType.APPLICATION_JSON).entity(Map.of("error", UNAUTHORIZED)).build();
    }

    @ServerExceptionMapper({ForbiddenException.class, io.quarkus.security.ForbiddenException.class})
    public Response forbidden() {
        return Response.status(403).type(MediaType.APPLICATION_JSON).entity(Map.of("error", FORBIDDEN)).build();
    }
}
