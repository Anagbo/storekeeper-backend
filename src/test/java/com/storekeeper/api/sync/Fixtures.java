package com.storekeeper.api.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.quarkus.arc.Arc;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

/** Loads the shared fixtures in contract/ and gives them fresh ids so tests do not collide. */
final class Fixtures {

    static final ObjectMapper JSON = new ObjectMapper();

    static final List<String> EVENTS =
            List.of("transaction", "payment", "reminder", "signature", "stockEvent", "attentionAck");
    static final List<String> THINGS = List.of("product", "customer", "supplier", "debt", "shop");

    private Fixtures() {
    }

    static ObjectNode load(String path) {
        try (InputStream in = Fixtures.class.getClassLoader().getResourceAsStream("contract/" + path)) {
            if (in == null) {
                throw new IllegalArgumentException("no fixture contract/" + path);
            }
            ObjectNode fixture = (ObjectNode) JSON.readTree(in);
            if (path.equals("batches/pull-latest-seq.json")) {
                // Bind the example epoch to the database used for this contract run.
                String epoch = storedEpoch(Arc.container().instance(AgroalDataSource.class).get()).toString();
                fixture.findParents("serverEpoch").forEach(parent -> ((ObjectNode) parent).put("serverEpoch", epoch));
            }
            return fixture;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static UUID storedEpoch(DataSource database) throws SQLException {
        try (Connection c = database.getConnection(); Statement query = c.createStatement();
                ResultSet row = query.executeQuery("SELECT server_epoch FROM server_settings")) {
            row.next();
            return row.getObject(1, UUID.class);
        }
    }

    /** A fixture event or thing with a new id, moved into {@code shop}. */
    static ObjectNode record(String path, UUID shop) {
        ObjectNode n = load(path);
        n.put("id", UUID.randomUUID().toString());
        n.put("shopId", shop.toString());
        if (n.path("kind").asText().equals("customer")) {
            // The fixture's example levels are not this shop's: none is listed.
            ((ObjectNode) n.get("changes")).putArray("allowedPriceLevelIds");
        }
        return n;
    }

    static ObjectNode batch(UUID shop, UUID device, List<? extends JsonNode> events, List<? extends JsonNode> things) {
        ObjectNode b = JSON.createObjectNode();
        b.put("deviceId", device.toString());
        b.put("batchId", UUID.randomUUID().toString());
        b.put("shopId", shop.toString());
        ArrayNode e = b.putArray("events");
        events.forEach(e::add);
        ArrayNode t = b.putArray("things");
        things.forEach(t::add);
        return b;
    }

    /** The change list of a merge scenario, as thing records for {@code id} in {@code shop}. */
    static List<ObjectNode> scenarioChanges(ObjectNode scenario, UUID shop, UUID id) {
        return java.util.stream.StreamSupport.stream(scenario.get("changes").spliterator(), false)
                .map(c -> {
                    ObjectNode t = JSON.createObjectNode();
                    t.put("id", id.toString());
                    t.put("shopId", shop.toString());
                    t.put("kind", scenario.get("kind").asText());
                    t.set("deviceId", c.get("deviceId"));
                    t.set("at", c.get("at"));
                    t.set("changes", c.get("changes").deepCopy());
                    return t;
                })
                .toList();
    }
}
