package com.storekeeper.api.auth;

import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.CallerSource;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Owner-only endpoints: shops, staff and devices. A salesperson token gets 403 from
 * every one. The token's role is checked first, then the membership in the database
 * (a token can be up to 15 minutes old).
 */
@Path("/v1")
@Authenticated
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class OwnerResource {

    @Inject
    CallerSource callers;

    @Inject
    AuthService auth;

    @POST
    @Path("/shops")
    public Response addShop(AuthApi.NewShop body) {
        Caller owner = callers.requireOwner();
        AuthApi.NewShop r = AuthResource.required(body);
        auth.addShop(owner.userId(), r);
        return Response.status(201).entity(Map.of("shopId", r.shopId())).build();
    }

    @POST
    @Path("/shops/{shopId}/staff")
    public Response addStaff(@PathParam("shopId") String shopId, AuthApi.NewStaff body) {
        UUID shop = AuthService.uuid(shopId, "shopId");
        Caller owner = callers.requireOwnerOf(shop);
        UUID userId = auth.addStaff(owner.userId(), shop, AuthResource.required(body));
        return Response.status(201).entity(Map.of("userId", userId.toString())).build();
    }

    @GET
    @Path("/shops/{shopId}/staff")
    public List<AuthApi.Staff> staff(@PathParam("shopId") String shopId) {
        UUID shop = AuthService.uuid(shopId, "shopId");
        Caller owner = callers.requireOwnerOf(shop);
        return auth.staff(owner.userId(), shop);
    }

    @POST
    @Path("/shops/{shopId}/staff/{userId}/remove")
    @Consumes(MediaType.WILDCARD) // no body
    public Response removeStaff(@PathParam("shopId") String shopId, @PathParam("userId") String userId) {
        UUID shop = AuthService.uuid(shopId, "shopId");
        Caller owner = callers.requireOwnerOf(shop);
        auth.removeStaff(owner.userId(), shop, AuthService.uuid(userId, "userId"));
        return Response.noContent().build();
    }

    @POST
    @Path("/shops/{shopId}/staff/{userId}/move")
    public Response moveStaff(@PathParam("shopId") String shopId, @PathParam("userId") String userId,
            AuthApi.MoveStaff body) {
        UUID shop = AuthService.uuid(shopId, "shopId");
        Caller owner = callers.requireOwnerOf(shop);
        auth.moveStaff(owner.userId(), shop, AuthService.uuid(userId, "userId"), AuthResource.required(body));
        return Response.noContent().build();
    }

    @POST
    @Path("/shops/{shopId}/staff/{userId}/reset-pin")
    public Response resetPin(@PathParam("shopId") String shopId, @PathParam("userId") String userId,
            AuthApi.ResetPin body) {
        UUID shop = AuthService.uuid(shopId, "shopId");
        Caller owner = callers.requireOwnerOf(shop);
        auth.resetStaffPin(owner.userId(), shop, AuthService.uuid(userId, "userId"), AuthResource.required(body));
        return Response.noContent().build();
    }

    @GET
    @Path("/devices")
    public List<AuthApi.Device> devices() {
        return auth.devices(callers.requireOwner().userId());
    }

    @POST
    @Path("/devices/{id}/revoke")
    @Consumes(MediaType.WILDCARD) // no body
    public AuthApi.DeviceRevoke revoke(@PathParam("id") String id) {
        Caller owner = callers.requireOwner();
        return auth.revokeDevice(owner.userId(), AuthService.uuid(id, "deviceId"));
    }
}
