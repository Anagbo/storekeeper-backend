package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.Test;

/**
 * An id that exists in another shop is refused like any other conflict: the reply, the log line
 * and what is stored neither name nor hint at that shop.
 */
@QuarkusTest
class CrossShopIdTest {

    /** One shop with its owner. */
    static final class Shop {
        final UUID id = UUID.randomUUID();
        final UUID owner = UUID.randomUUID();
        final UUID device = UUID.randomUUID();
        final String token = TestTokens.token(owner, Role.OWNER, id);

        ObjectNode event(UUID recordId) {
            ObjectNode e = Fixtures.record("events/payment.json", id);
            e.put("id", recordId.toString());
            e.put("actorId", owner.toString());
            return e;
        }

        ObjectNode thing(UUID recordId, String name) {
            ObjectNode t = Fixtures.record("things/product.json", id);
            t.put("id", recordId.toString());
            ((ObjectNode) t.get("changes")).put("name", name);
            return t;
        }

        JsonNode push(List<ObjectNode> events, List<ObjectNode> things) {
            return json(given().auth().oauth2(token).contentType(ContentType.JSON)
                    .body(Fixtures.batch(id, device, events, things).toString())
                    .post("/v1/sync/push").then().statusCode(200).extract().asString());
        }

        JsonNode pull() {
            return json(given().auth().oauth2(token).queryParam("shopId", id.toString())
                    .get("/v1/sync/pull").then().statusCode(200).extract().asString());
        }
    }

    @Test
    void anIdOfAnotherShopGetsThePlainConflict() {
        Shop first = new Shop();
        Shop second = new Shop();
        UUID eventId = UUID.randomUUID();
        UUID thingId = UUID.randomUUID();
        assertEquals(0, first.push(List.of(first.event(eventId)), List.of(first.thing(thingId, "Milo")))
                .get("rejected").size());
        JsonNode before = first.pull();

        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Handler capture = capture(lines);
        Logger.getLogger("").addHandler(capture);
        JsonNode reply;
        try {
            reply = second.push(List.of(second.event(eventId)), List.of(second.thing(thingId, "Other")));
        } finally {
            Logger.getLogger("").removeHandler(capture);
        }

        // Exactly id and the generic reason, and a cursor that is the second shop's own (empty).
        assertEquals(json("""
                {"acceptedIds":[],"rejected":[{"id":"%s","reason":"conflict"},{"id":"%s","reason":"conflict"}],
                 "cursor":0}""".formatted(eventId, thingId)), reply);
        List<String> refusals = lines.stream().filter(l -> l.startsWith("rejected ")).toList();
        assertEquals(2, refusals.size(), "one log line per refused record: " + lines);
        for (String line : lines) {
            assertFalse(line.contains(first.id.toString()) || line.contains(first.owner.toString())
                    || line.contains(first.device.toString()), "log names the other shop: " + line);
            assertFalse(line.toLowerCase().contains("another shop"), "log hints at another shop: " + line);
        }
        // Nothing stored for the second shop, nothing changed in the first.
        JsonNode mine = second.pull();
        assertEquals(0, mine.get("events").size());
        assertEquals(0, mine.get("things").size());
        assertEquals(before, first.pull());
    }

    private static Handler capture(List<String> lines) {
        return new Handler() {
            @Override
            public void publish(LogRecord r) {
                lines.add(r instanceof ExtLogRecord e ? e.getFormattedMessage() : String.valueOf(r.getMessage()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    private static JsonNode json(String body) {
        try {
            return Fixtures.JSON.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
