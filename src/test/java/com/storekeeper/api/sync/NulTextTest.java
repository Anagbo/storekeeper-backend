package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Audit S-16: a record with the character U+0000 in any text is invalid for that record only, never a 500. */
@QuarkusTest
class NulTextTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final String token = TestTokens.owner(shop);

    @Test
    void aNulInAnyTextRejectsThatRecordAndTheRestOfTheBatchIsStored() {
        ObjectNode good = Fixtures.record("events/reminder.json", shop);
        ObjectNode inPayload = Fixtures.record("events/reminder.json", shop);
        ((ObjectNode) inPayload.get("payload")).put("note", "a\u0000b");
        ObjectNode inNestedKey = Fixtures.record("events/reminder.json", shop);
        ((ObjectNode) inNestedKey.get("payload")).putObject("extra").put("k\u0000", "v");
        ObjectNode inLine = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) inLine.get("payload")).put("items_json",
                "[{\"productId\":null,\"name\":\"Bad\\u0000name\",\"quantityMilli\":1000,\"unit\":\"piece\","
                        + "\"unitPricePesewas\":100,\"total_amount\":100}]");
        ObjectNode inThing = Fixtures.record("things/customer.json", shop);
        ((ObjectNode) inThing.get("changes")).put("name", "Ama\u0000");
        ObjectNode goodThing = Fixtures.record("things/customer.json", shop);

        String body = Fixtures.batch(shop, device, List.of(inPayload, good, inNestedKey, inLine),
                List.of(inThing, goodThing)).toString();
        JsonPath res = given().auth().oauth2(token).contentType(ContentType.JSON).body(body)
                .post("/v1/sync/push").then().statusCode(200).extract().jsonPath();
        assertEquals(List.of(good.get("id").asText(), goodThing.get("id").asText()), res.getList("acceptedIds"));
        assertEquals(List.of("invalid", "invalid", "invalid", "invalid"), res.getList("rejected.reason"));
    }
}
