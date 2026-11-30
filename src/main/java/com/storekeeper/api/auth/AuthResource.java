package com.storekeeper.api.auth;

import com.storekeeper.api.auth.AuthApi.Session;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * Sign-in endpoints. None needs a bearer token: each proves itself with a PIN,
 * a recovery code or a refresh token. Errors are {@code {"error": code}}.
 */
@Path("/v1/auth")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class AuthResource {

    @Inject
    AuthService auth;

    @POST
    @Path("/register-shop")
    public Response registerShop(AuthApi.RegisterShop body) {
        return Response.status(201).entity(auth.registerShop(required(body))).build();
    }

    @POST
    @Path("/login")
    public Session login(AuthApi.Login body) {
        return auth.login(required(body));
    }

    @POST
    @Path("/change-pin")
    public Session changePin(AuthApi.ChangePin body) {
        return auth.changePin(required(body));
    }

    @POST
    @Path("/recover-owner-pin")
    public Session recoverOwnerPin(AuthApi.RecoverOwnerPin body) {
        return auth.recoverOwnerPin(required(body));
    }

    @POST
    @Path("/refresh")
    public Session refresh(AuthApi.RefreshRequest body) {
        return auth.refresh(required(body).refreshToken());
    }

    @POST
    @Path("/logout")
    public Response logout(AuthApi.RefreshRequest body) {
        auth.logout(required(body).refreshToken());
        return Response.noContent().build();
    }

    static <T> T required(T body) {
        if (body == null) {
            throw AuthFailure.invalid("body");
        }
        return body;
    }
}
