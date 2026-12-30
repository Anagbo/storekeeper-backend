package com.storekeeper.api.sync;

import com.storekeeper.api.access.CallerSource;
import com.storekeeper.api.auth.AuthFailure;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.UUID;

/** Who changed which price or cost of a shop, for its owner and its viewers. A salesperson gets 403. */
@Path("/v1/shops/{shopId}/changes")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class ShopChangeResource {

    static final int MAX_CHANGES = 500;

    @Inject
    CallerSource callers;

    @Inject
    ShopChanges changes;

    @GET
    public ShopChanges.Page changes(@PathParam("shopId") String shopId,
            @QueryParam("after") @DefaultValue("0") long after,
            @QueryParam("limit") @DefaultValue("500") int limit) {
        UUID shop;
        try {
            shop = UUID.fromString(shopId);
        } catch (IllegalArgumentException e) {
            throw AuthFailure.invalid("shopId");
        }
        if (after < 0 || limit < 1) {
            throw new BadRequestException("after must be >= 0 and limit >= 1");
        }
        return changes.read(callers.requireOwnerOrViewerOf(shop), shop, after, Math.min(limit, MAX_CHANGES));
    }
}
