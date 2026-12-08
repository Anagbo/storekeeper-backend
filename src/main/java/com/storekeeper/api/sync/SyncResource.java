package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.CallerSource;
import com.storekeeper.api.sync.PushRecords.Checked;
import com.storekeeper.api.sync.PushRecords.Event;
import com.storekeeper.api.sync.PushRecords.Thing;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Sync endpoints. Wire format: contract/README.md. */
@Path("/v1/sync")
@Authenticated
public class SyncResource {

    public static final int MAX_RECORDS = 200;
    public static final int MAX_BYTES = 256 * 1024;
    public static final int MAX_PULL = 500;

    @Inject
    CallerSource callers;

    @Inject
    SyncService sync;

    @Inject
    ObjectMapper mapper;

    @POST
    @Path("/push")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response push(byte[] body) {
        if (body.length > MAX_BYTES) {
            return tooLarge();
        }
        JsonNode batch;
        try {
            batch = mapper.readTree(body);
        } catch (IOException e) {
            throw new BadRequestException("body is not JSON");
        }
        if (batch == null || !batch.isObject()) {
            throw new BadRequestException("body must be an object");
        }
        UUID shopId = uuid(batch, "shopId");
        uuid(batch, "deviceId");
        uuid(batch, "batchId");
        JsonNode events = array(batch, "events");
        JsonNode things = array(batch, "things");
        boolean restore = restore(batch);
        Caller caller = caller(shopId);
        if (events.size() + things.size() > MAX_RECORDS) {
            return tooLarge();
        }
        Instant now = Instant.now();
        List<Checked<Event>> checkedEvents = new ArrayList<>();
        for (JsonNode e : events) {
            checkedEvents.add(PushRecords.event(e, shopId, caller, now, restore));
        }
        List<Checked<Thing>> checkedThings = new ArrayList<>();
        for (JsonNode t : things) {
            checkedThings.add(PushRecords.thing(t, shopId, caller, now, restore));
        }
        return Response.ok(sync.push(caller, shopId, checkedEvents, checkedThings, restore)).build();
    }

    /** The batch's {@code restore} flag: absent or null is false; anything but a JSON boolean is 400. */
    private static boolean restore(JsonNode batch) {
        JsonNode v = batch.get("restore");
        if (v == null || v.isNull()) {
            return false;
        }
        if (!v.isBoolean()) {
            throw new BadRequestException("restore must be true or false");
        }
        return v.asBoolean();
    }

    /** Records of one shop after {@code since}, in seq order. One cursor per shop. */
    @GET
    @Path("/pull")
    @Produces(MediaType.APPLICATION_JSON)
    public SyncService.PullResult pull(@QueryParam("shopId") String shopId,
            @QueryParam("since") @DefaultValue("0") long since,
            @QueryParam("limit") @DefaultValue("500") int limit) {
        UUID shop;
        try {
            shop = UUID.fromString(shopId == null ? "" : shopId);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("shopId must be a UUID");
        }
        if (since < 0 || limit < 1) {
            throw new BadRequestException("since must be >= 0 and limit >= 1");
        }
        Caller caller = caller(shop);
        return sync.pull(caller, shop, since, Math.min(limit, MAX_PULL));
    }

    /**
     * The caller, if the token lists {@code shopId}. Otherwise 403, with the reason when one
     * applies: a moved person's token from a later refresh no longer lists the old shop, and the
     * phone must still hear {@code moved_shop} (or {@code removed_from_shop}, {@code device_revoked}).
     */
    private Caller caller(UUID shopId) {
        Caller caller = callers.current();
        if (!caller.mayAccess(shopId)) {
            throw sync.refusal(caller, shopId);
        }
        return caller;
    }

    private static Response tooLarge() {
        return Response.status(413)
                .type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", "batch_too_large", "maxRecords", MAX_RECORDS, "maxBytes", MAX_BYTES))
                .build();
    }

    private static UUID uuid(JsonNode n, String field) {
        try {
            return UUID.fromString(n.path(field).asText(""));
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(field + " must be a UUID");
        }
    }

    private static JsonNode array(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            return JsonNodeFactory.instance.arrayNode();
        }
        if (!v.isArray()) {
            throw new BadRequestException(field + " must be an array");
        }
        return v;
    }
}
