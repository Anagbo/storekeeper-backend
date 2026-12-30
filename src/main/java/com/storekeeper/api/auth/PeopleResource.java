package com.storekeeper.api.auth;

import com.storekeeper.api.access.CallerSource;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.UUID;

/** Who the records of a shop name, for its owner and its viewers. A salesperson gets 403. */
@Path("/v1/shops/{shopId}/people")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class PeopleResource {

    @Inject
    CallerSource callers;

    @Inject
    People people;

    @GET
    public List<AuthApi.Person> people(@PathParam("shopId") String shopId) {
        UUID shop = AuthService.uuid(shopId, "shopId");
        return people.of(callers.requireOwnerOrViewerOf(shop), shop);
    }
}
