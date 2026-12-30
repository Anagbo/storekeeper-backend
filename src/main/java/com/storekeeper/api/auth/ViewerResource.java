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

/**
 * The owner's calls for their viewers. A viewer belongs to the account and not to one shop, so no shop
 * id is in the path. The token's role is checked first, then the database, as in {@link OwnerResource}.
 */
@Path("/v1/viewers")
@Authenticated
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class ViewerResource {

    @Inject
    CallerSource callers;

    @Inject
    Viewers viewers;

    @Inject
    RateLimiter limits;

    @POST
    public Response add(AuthApi.NewViewer body) {
        Caller owner = callers.requireOwner();
        AuthApi.NewViewer r = AuthResource.required(body);
        limits.viewerAdd(owner.userId());
        return Response.status(201).entity(Map.of("userId", viewers.add(owner.userId(), r).toString())).build();
    }

    @GET
    public List<AuthApi.Viewer> list() {
        return viewers.list(callers.requireOwner().userId());
    }

    @POST
    @Path("/{id}/sees-profit")
    public Response seesProfit(@PathParam("id") String id, AuthApi.SeesProfit body) {
        Caller owner = callers.requireOwner();
        viewers.setSeesProfit(owner.userId(), AuthService.uuid(id, "viewerId"), AuthResource.required(body));
        return Response.noContent().build();
    }

    @POST
    @Path("/{id}/reset-pin")
    public Response resetPin(@PathParam("id") String id, AuthApi.ResetPin body) {
        Caller owner = callers.requireOwner();
        viewers.resetPin(owner.userId(), AuthService.uuid(id, "viewerId"), AuthResource.required(body));
        return Response.noContent().build();
    }

    /** Works on every plan: taking access away is never refused for plan reasons. */
    @POST
    @Path("/{id}/remove")
    @Consumes(MediaType.WILDCARD) // no body
    public Response remove(@PathParam("id") String id) {
        Caller owner = callers.requireOwner();
        viewers.remove(owner.userId(), AuthService.uuid(id, "viewerId"));
        return Response.noContent().build();
    }
}
