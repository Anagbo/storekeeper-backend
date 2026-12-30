package com.storekeeper.api.auth;

import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.CallerSource;
import com.storekeeper.api.access.ViewOnly;
import io.quarkus.security.Authenticated;
import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

/**
 * Called by a phone about itself: the device is the one in the access token, never one from the
 * request. Any signed-in user of the shop on that phone may call them, except a viewer.
 */
@Path("/v1/device")
@Authenticated
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class DeviceResource {

    @Inject
    CallerSource callers;

    @Inject
    SharedPhones sharedPhones;

    @Inject
    AuthService auth;

    @Inject
    RateLimiter limits;

    @Inject
    ClientAddress clientAddress;

    @Context
    HttpServerRequest request;

    /**
     * This phone's shared setting in the shop and, while shared, its sellers with their PIN hashes.
     * A viewer is refused although it is a read: he never sells, and the hashes are not for him.
     */
    @GET
    @Path("/sellers")
    public AuthApi.PhoneSellers sellers(@QueryParam("shopId") String shopId) {
        ViewOnly.refuseViewer(callers.current());
        java.util.UUID shop = AuthService.uuid(shopId, "shopId");
        return sharedPhones.forPhone(callers.requireShop(shop), shop);
    }

    /** A seller changed their PIN on this phone: the new salt and hash the phone computed. Rate limited like sign-in. */
    @POST
    @Path("/sellers/{userId}/pin")
    public AuthApi.SellerPinState changeSellerPin(@PathParam("userId") String userId, AuthApi.ChangedSellerPin body) {
        Caller caller = callers.current();
        AuthApi.ChangedSellerPin r = AuthResource.required(body);
        limits.attempt(ip(), auth.phoneOf(caller.userId()));
        return sharedPhones.changeFromPhone(caller, AuthService.uuid(userId, "userId"), r);
    }

    private String ip() {
        return clientAddress.of(request);
    }
}
