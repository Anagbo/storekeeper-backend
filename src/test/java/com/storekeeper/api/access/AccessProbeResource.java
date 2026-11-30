package com.storekeeper.api.access;

import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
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
}
