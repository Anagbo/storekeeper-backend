package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A sale line of an uncounted item may leave out {@code stockBeforeMilli} or send it as null: the
 * server does not read it, so both are accepted and answered alike, for the owner and a salesperson.
 */
@QuarkusTest
class UncountedSaleLineTest {

    static final String MISSING = """
            [{"productId":"0193a8c0-0000-7000-8000-000000000201","name":"Milo","quantityMilli":2000,"unit":"piece",\
            "unitPricePesewas":1200,"total_amount":2400}]""";

    static final String NULL = """
            [{"productId":"0193a8c0-0000-7000-8000-000000000201","name":"Milo","quantityMilli":2000,"unit":"piece",\
            "unitPricePesewas":1200,"total_amount":2400,"stockBeforeMilli":null}]""";

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();

    @Test
    void missingAndNullAreTreatedTheSameForTheOwner() {
        check(Role.OWNER);
    }

    @Test
    void missingAndNullAreTreatedTheSameForASalesperson() {
        check(Role.SALESPERSON);
    }

    private void check(Role role) {
        UUID user = UUID.randomUUID();
        String token = TestTokens.token(user, role, shop);
        ObjectNode missing = sale(user, MISSING);
        ObjectNode explicit = sale(user, NULL);

        JsonNode first = push(token, missing);
        JsonNode second = push(token, explicit);
        assertEquals(accepted(missing), first.get("acceptedIds"));
        assertEquals(accepted(explicit), second.get("acceptedIds"));
        assertEquals(0, first.get("rejected").size());
        assertEquals(0, second.get("rejected").size());
        // A retry of either body is accepted again.
        assertEquals(accepted(missing), push(token, missing).get("acceptedIds"));
        assertEquals(accepted(explicit), push(token, explicit).get("acceptedIds"));

        // Both come back as sent: the lines are not rewritten, filled in or dropped.
        JsonNode events = json(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().asString()).get("events");
        assertEquals(2, events.size());
        assertEquals(MISSING, events.get(0).get("payload").get("items_json").asText());
        assertEquals(NULL, events.get(1).get("payload").get("items_json").asText());
    }

    private ObjectNode sale(UUID actor, String lines) {
        ObjectNode e = Fixtures.record("events/transaction.json", shop);
        e.put("actorId", actor.toString());
        ((ObjectNode) e.get("payload")).put("items_json", lines);
        return e;
    }

    private static JsonNode accepted(ObjectNode record) {
        return Fixtures.JSON.createArrayNode().add(record.get("id").asText());
    }

    private JsonNode push(String token, ObjectNode event) {
        return json(given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(Fixtures.batch(shop, device, List.of(event), List.of()).toString())
                .post("/v1/sync/push").then().statusCode(200).extract().asString());
    }

    private static JsonNode json(String body) {
        try {
            return Fixtures.JSON.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
