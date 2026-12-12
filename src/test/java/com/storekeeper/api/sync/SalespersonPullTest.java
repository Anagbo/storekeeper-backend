package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Audit S-4: a salesperson's pull leaves out money spent ({@code expense}), supplier payments and
 * suppliers; the owner's pull has them, and the cursor moves past them all the same.
 */
@QuarkusTest
class SalespersonPullTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();

    ObjectNode transaction(String kind) {
        ObjectNode e = Fixtures.record("events/transaction.json", shop);
        e.put("deviceId", device.toString());
        ObjectNode p = (ObjectNode) e.get("payload");
        p.put("type", kind);
        if (!kind.equals("sale")) {
            p.put("items_json", "[]");
        }
        return e;
    }

    ObjectNode supplier() {
        ObjectNode t = Fixtures.record("things/supplier.json", shop);
        t.put("deviceId", device.toString());
        return t;
    }

    static JsonNode json(String s) {
        try {
            return Fixtures.JSON.readTree(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode push(String token, ObjectNode batch) {
        return json(given().auth().oauth2(token).contentType(ContentType.JSON).body(batch.toString())
                .post("/v1/sync/push").then().statusCode(200).extract().asString());
    }

    JsonNode pull(String token, long since, int limit) {
        return json(given().auth().oauth2(token).queryParam("shopId", shop.toString()).queryParam("since", since)
                .queryParam("limit", limit).get("/v1/sync/pull").then().statusCode(200).extract().asString());
    }

    static Set<String> transactionKinds(JsonNode page) {
        Set<String> kinds = new TreeSet<>();
        page.get("events").forEach(e -> kinds.add(e.get("type").asText() + "/" + e.path("payload").path("type").asText()));
        return kinds;
    }

    static Set<String> thingKinds(JsonNode page) {
        Set<String> kinds = new TreeSet<>();
        page.get("things").forEach(t -> kinds.add(t.get("kind").asText()));
        return kinds;
    }

    @Test
    void aSalespersonPullsNoExpenseSupplierPaymentOrSupplierAndTheOwnerPullsThemAll() {
        String owner = TestTokens.owner(shop);
        String salesperson = TestTokens.salesperson(shop);
        ObjectNode customer = Fixtures.record("things/customer.json", shop);
        customer.put("deviceId", device.toString());
        JsonNode r = push(owner, Fixtures.batch(shop, device,
                List.of(transaction("sale"), transaction("expense"), transaction("supplier_payment")),
                List.of(supplier(), customer)));
        assertEquals(0, r.get("rejected").size(), r.toString());

        JsonNode mine = pull(owner, 0, 500);
        assertEquals(Set.of("transaction/expense", "transaction/sale", "transaction/supplier_payment"),
                transactionKinds(mine));
        assertEquals(Set.of("customer", "supplier"), thingKinds(mine));

        JsonNode theirs = pull(salesperson, 0, 500);
        assertEquals(Set.of("transaction/sale"), transactionKinds(theirs));
        assertEquals(Set.of("customer"), thingKinds(theirs));
        assertEquals(mine.get("cursor").asLong(), theirs.get("cursor").asLong());
        assertEquals(mine.get("latestSeq").asLong(), theirs.get("latestSeq").asLong());
    }

    @Test
    void theCursorMovesPastWhatIsLeftOut() {
        String owner = TestTokens.owner(shop);
        String salesperson = TestTokens.salesperson(shop);
        long before = push(owner, Fixtures.batch(shop, device, List.of(transaction("sale")), List.of()))
                .get("cursor").asLong();
        push(owner, Fixtures.batch(shop, device, List.of(transaction("expense"), transaction("supplier_payment")),
                List.of(supplier())));
        long last = pull(owner, 0, 500).get("cursor").asLong();
        assertTrue(last > before);

        JsonNode page = pull(salesperson, before, 500);
        assertEquals(0, page.get("events").size(), page.toString());
        assertEquals(0, page.get("things").size(), page.toString());
        assertEquals(last, page.get("cursor").asLong());
        assertFalse(page.get("hasMore").asBoolean());

        // Page by page, too: each page moves on although it carries nothing.
        long cursor = before;
        List<Long> cursors = new ArrayList<>();
        boolean more = true;
        while (more) {
            JsonNode p = pull(salesperson, cursor, 1);
            assertEquals(0, p.get("events").size() + p.get("things").size(), p.toString());
            assertTrue(p.get("cursor").asLong() > cursor || !p.get("hasMore").asBoolean());
            cursor = p.get("cursor").asLong();
            cursors.add(cursor);
            more = p.get("hasMore").asBoolean();
        }
        assertEquals(last, cursor);
        assertEquals(3, cursors.size(), cursors.toString());
    }

    @Test
    void theOwnersRestorePushStillStoresThem() {
        String owner = TestTokens.owner(shop);
        String salesperson = TestTokens.salesperson(shop);
        ObjectNode expense = transaction("expense");
        ObjectNode payment = transaction("supplier_payment");
        payment.put("actorId", UUID.randomUUID().toString()); // made by someone else before the wipe
        ObjectNode supplier = supplier();
        ObjectNode batch = Fixtures.batch(shop, device, List.of(expense, payment), List.of(supplier));
        batch.put("restore", true);
        JsonNode r = push(owner, batch);
        assertEquals(0, r.get("rejected").size(), r.toString());
        assertEquals(3, r.get("acceptedIds").size(), r.toString());

        JsonNode mine = pull(owner, 0, 500);
        assertEquals(Set.of("transaction/expense", "transaction/supplier_payment"), transactionKinds(mine));
        assertEquals(Set.of("supplier"), thingKinds(mine));
        JsonNode theirs = pull(salesperson, 0, 500);
        assertEquals(0, theirs.get("events").size() + theirs.get("things").size(), theirs.toString());
    }
}
