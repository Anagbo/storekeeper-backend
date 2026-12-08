package com.storekeeper.api.auth;

import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.CallerSource;
import com.storekeeper.api.auth.AuthApi.Session;
import io.quarkus.security.Authenticated;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * Sign-in endpoints. All but {@code new-recovery-code} work without a bearer token: each
 * proves itself with a PIN, a recovery code or a refresh token. Errors are {@code {"error": code}}.
 */
@Path("/v1/auth")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class AuthResource {

    @Inject
    AuthService auth;

    @Inject
    RateLimiter limits;

    @Inject
    CallerSource callers;

    @Context
    HttpServerRequest request;

    @POST
    @Path("/register-shop")
    public Response registerShop(AuthApi.RegisterShop body) {
        limits.attempt(ip(), required(body).phone());
        return Response.status(201).entity(auth.registerShop(body)).build();
    }

    @POST
    @Path("/login")
    public Session login(AuthApi.Login body) {
        limits.attempt(ip(), required(body).phone());
        return auth.login(body);
    }

    @POST
    @Path("/change-pin")
    public Session changePin(AuthApi.ChangePin body) {
        limits.attempt(ip(), required(body).phone());
        return auth.changePin(body);
    }

    @POST
    @Path("/recover-owner-pin")
    public Session recoverOwnerPin(AuthApi.RecoverOwnerPin body) {
        limits.attempt(ip(), required(body).phone());
        return auth.recoverOwnerPin(body);
    }

    /** A signed-in owner makes a new recovery code; body {@code {pin}}. The old code stops working. */
    @POST
    @Path("/new-recovery-code")
    @Authenticated
    public AuthApi.RecoveryCode newRecoveryCode(AuthApi.NewRecoveryCode body) {
        Caller owner = callers.requireOwner();
        AuthApi.NewRecoveryCode r = required(body);
        limits.attempt(ip(), auth.phoneOf(owner.userId()));
        return auth.newRecoveryCode(owner.userId(), owner.deviceId(), r);
    }

    private String ip() {
        SocketAddress a = request == null ? null : request.remoteAddress();
        return a == null ? null : a.hostAddress();
    }

    @POST
    @Path("/refresh")
    public Session refresh(AuthApi.RefreshRequest body) {
        return auth.refresh(required(body).refreshToken(), body.deviceId());
    }

    @POST
    @Path("/logout")
    public Response logout(AuthApi.LogoutRequest body) {
        auth.logout(required(body).refreshToken(), Boolean.TRUE.equals(body.unlinkDevice()));
        return Response.noContent().build();
    }

    static <T> T required(T body) {
        if (body == null) {
            throw AuthFailure.invalid("body");
        }
        return body;
    }
}
