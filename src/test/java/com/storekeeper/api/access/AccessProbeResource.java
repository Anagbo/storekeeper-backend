package com.storekeeper.api.access;

import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.Map;
import java.util.UUID;

/** Test-only endpoint that exercises {@link CallerSource} the way the sync endpoints do. */
@Path("/test/access")
@Authenticated
public class AccessProbeResource {

    @Inject
    CallerSource callers;

    @GET
    @Path("/{shopId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> probe(@PathParam("shopId") UUID shopId) {
        Caller c = callers.requireShop(shopId);
        return Map.of("userId", c.userId().toString(), "role", c.role().claim(), "shops", c.shopIds().size(),
                "deviceId", c.deviceId().toString());
    }

    // Endpoints as someone may add them later, with no word about the viewer: ViewOnly must close them.

    @POST
    @Path("/{shopId}/later")
    public void laterPost(@PathParam("shopId") UUID shopId) {
        callers.requireShop(shopId);
    }

    @PUT
    @Path("/{shopId}/later")
    public void laterPut(@PathParam("shopId") UUID shopId) {
        callers.requireShop(shopId);
    }

    @PATCH
    @Path("/{shopId}/later")
    public void laterPatch(@PathParam("shopId") UUID shopId) {
        callers.requireShop(shopId);
    }

    @DELETE
    @Path("/{shopId}/later")
    public void laterDelete(@PathParam("shopId") UUID shopId) {
        callers.requireShop(shopId);
    }
}
