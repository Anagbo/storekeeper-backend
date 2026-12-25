package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * contract/README.md: payload fields the server does not check, also ones it does not know, are
 * stored and returned as sent, to the owner and to a salesperson.
 */
@QuarkusTest
class UncheckedFieldsEchoTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final String ownerToken = TestTokens.token(owner, Role.OWNER, shop);
    final String sellerToken = TestTokens.token(UUID.randomUUID(), Role.SALESPERSON, shop);

    @Test
    void aCreditSaleKeepsInvoiceNoFirstDueDateAndAnUnknownField() {
        ObjectNode sale = record("events/transaction-credit-sale.json");
        payload(sale).put("invoice_no", "INV-7QX2-A-0042").put("firstDueDate", "2027-01-08")
                .putObject("fieldTheServerDoesNotKnow").put("text", "Kept as sent").put("number", 7).putNull("empty");
        assertComesBackUnchanged(sale, List.of("invoice_no", "firstDueDate", "fieldTheServerDoesNotKnow"));
    }

    @Test
    void aStockEventKeepsDeliveryIdArrivedAtAndCorrectionOf() {
        ObjectNode stock = record("events/stockEvent.json");
        payload(stock).put("deliveryId", UUID.randomUUID().toString()).put("arrivedAt", 1795910400000L)
                .put("correctionOf", UUID.randomUUID().toString());
        assertComesBackUnchanged(stock, List.of("deliveryId", "arrivedAt", "correctionOf"));
    }

    private ObjectNode record(String fixture) {
        return Fixtures.record(fixture, shop).put("deviceId", device.toString()).put("actorId", owner.toString());
    }

    private static ObjectNode payload(ObjectNode event) {
        return (ObjectNode) event.get("payload");
    }

    /** Pushed by the owner; each field is compared for both roles, the whole payload for the owner. */
    private void assertComesBackUnchanged(ObjectNode event, List<String> fields) {
        assertEquals(List.of(), SalespersonCostStampTest.reasons(SalespersonPullTest.push(ownerToken,
                Fixtures.batch(shop, device, List.of(event), List.of()))));
        for (String token : List.of(ownerToken, sellerToken)) {
            JsonNode pulled = pulledPayload(token);
            for (String field : fields) {
                assertEquals(payload(event).get(field), pulled.get(field), field);
            }
        }
        assertEquals(payload(event), pulledPayload(ownerToken));
    }

    /** The payload of the shop's only event. */
    private JsonNode pulledPayload(String token) {
        JsonNode events = SalespersonPullTest.json(given().auth().oauth2(token)
                .queryParam("shopId", shop.toString()).queryParam("since", 0).queryParam("limit", 500)
                .get("/v1/sync/pull").then().statusCode(200).extract().asString()).get("events");
        assertEquals(1, events.size());
        return events.get(0).get("payload");
    }
}
