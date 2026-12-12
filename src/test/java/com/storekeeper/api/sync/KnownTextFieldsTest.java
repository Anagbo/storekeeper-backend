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
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@QuarkusTest
class KnownTextFieldsTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final String token = TestTokens.owner(shop);

    @Test
    void objectsAndArraysInKnownTextFieldsRejectOnlyTheAffectedRecords() {
        ObjectNode badCustomer = Fixtures.record("things/customer.json", shop);
        ((ObjectNode) badCustomer.get("changes")).putObject("name").put("first", "Ama");
        ObjectNode badSaleNote = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) badSaleNote.get("payload")).putArray("note").add("A note");
        ObjectNode badLineName = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) badLineName.get("payload")).put("items_json", """
                [{"productId":null,"name":{"text":"Other amount"},"total_amount":900}]
                """);
        ObjectNode goodCustomer = Fixtures.record("things/customer.json", shop);

        JsonPath response = push(List.of(badSaleNote, badLineName), List.of(badCustomer, goodCustomer));
        assertEquals(List.of(id(goodCustomer)), response.getList("acceptedIds"));
        assertEquals(List.of(id(badSaleNote), id(badLineName), id(badCustomer)), response.getList("rejected.id"));
        assertEquals(List.of("invalid", "invalid", "invalid"), response.getList("rejected.reason"));

        JsonPath pull = given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().jsonPath();
        assertEquals(List.of(id(goodCustomer)), pull.getList("things.id"));
        assertEquals(List.of(), pull.getList("events"));
    }

    @Test
    void allContractEventAndThingFixturesAreAcceptedInOneBatch() {
        List<ObjectNode> events = Fixtures.EVENTS.stream()
                .map(type -> Fixtures.record("events/" + type + ".json", shop)).toList();
        List<ObjectNode> things = Fixtures.THINGS.stream().map(kind -> {
            ObjectNode thing = Fixtures.record("things/" + kind + ".json", shop);
            if (kind.equals("shop")) {
                thing.put("id", shop.toString());
            }
            return thing;
        }).toList();

        JsonPath response = push(events, things);
        assertEquals(Stream.concat(events.stream(), things.stream()).map(KnownTextFieldsTest::id).toList(),
                response.getList("acceptedIds"));
        assertEquals(List.of(), response.getList("rejected"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staffNameCannotBeAnObjectOrArray(boolean array) {
        ObjectNode request = (ObjectNode) Fixtures.load("auth/staff-create.json").get("request");
        if (array) {
            request.putArray("name").add("Kofi");
        } else {
            request.putObject("name").put("first", "Kofi");
        }
        given().auth().oauth2(token).contentType(ContentType.JSON).body(request.toString())
                .post("/v1/shops/{shopId}/staff", shop).then().statusCode(400);
    }

    private JsonPath push(List<ObjectNode> events, List<ObjectNode> things) {
        return given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(Fixtures.batch(shop, device, events, things).toString())
                .post("/v1/sync/push").then().statusCode(200).extract().jsonPath();
    }

    private static String id(ObjectNode record) {
        return record.get("id").asText();
    }
}
