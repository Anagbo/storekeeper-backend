package com.storekeeper.api.auth;

import com.storekeeper.api.access.CallerSource;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;

/** What was done with a viewer, for the viewer and their owner to read ({@link Viewers#events}). */
@Path("/v1/viewer-events")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class ViewerEventResource {

    @Inject
    CallerSource callers;

    @Inject
    Viewers viewers;

    @GET
    public List<AuthApi.ViewerEvent> events() {
        return viewers.events(callers.current());
    }
}
