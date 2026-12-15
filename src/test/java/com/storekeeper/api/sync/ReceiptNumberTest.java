package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * rules_global.receipt_identity: a transaction's optional {@code receipt_no} is stored and
 * returned unchanged to every role; letters, digits and dashes only, 1 to 24 characters.
 */
@QuarkusTest
class ReceiptNumberTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final UUID seller = UUID.randomUUID();
    final String ownerToken = TestTokens.token(owner, Role.OWNER, shop);
    final String sellerToken = TestTokens.token(seller, Role.SALESPERSON, shop);
    long at = 1796022000000L;

    final List<String> logLines = Collections.synchronizedList(new ArrayList<>());
    final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            StringBuilder sb = new StringBuilder(String.valueOf(
                    r instanceof ExtLogRecord e ? e.getFormattedMessage() : r.getMessage()));
            if (r.getParameters() != null) {
                for (Object p : r.getParameters()) {
                    sb.append(' ').append(p);
                }
            }
            if (r.getThrown() != null) {
                sb.append(' ').append(r.getThrown());
            }
            logLines.add(sb.toString());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @Inject
    AgroalDataSource database;

    @BeforeEach
    void listen() {
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
    }

    @AfterEach
    void stop() {
        Logger.getLogger("").removeHandler(capture);
    }

    UUID item(long cost) {
        UUID id = UUID.randomUUID();
        ObjectNode t = Fixtures.record("things/product.json", shop);
        t.put("id", id.toString());
        t.put("deviceId", device.toString());
        t.put("at", at += 1000);
        ((ObjectNode) t.get("changes")).put("name", "Milo").put("cost_price_pesewas", cost);
        assertEquals(List.of(), reasons(push(ownerToken, t)));
        return id;
    }

    /** A cash sale by {@code actor} of one line, with {@code receiptNo} (null: the field is left out). */
    ObjectNode sale(UUID actor, UUID productId, Object receiptNo) {
        ObjectNode e = Fixtures.record("events/transaction.json", shop);
        e.put("deviceId", device.toString());
        e.put("actorId", actor.toString());
        ObjectNode p = (ObjectNode) e.get("payload");
        p.put("amountPesewas", 1200).put("total_amount", 1200).put("cashReceivedPesewas", 1200);
        p.put("items_json", "[" + SalespersonCostStampTest.line(productId, "null") + "]");
        p.remove(PushRecords.RECEIPT_NO);
        if (receiptNo instanceof String s) {
            p.put(PushRecords.RECEIPT_NO, s);
        } else if (receiptNo instanceof JsonNode n) {
            p.set(PushRecords.RECEIPT_NO, n);
        }
        return e;
    }

    JsonNode push(String token, ObjectNode record) {
        boolean event = record.has("payload");
        return SalespersonPullTest.push(token, Fixtures.batch(shop, device,
                event ? List.of(record) : List.of(), event ? List.of() : List.of(record)));
    }

    static List<String> reasons(JsonNode result) {
        return SalespersonCostStampTest.reasons(result);
    }

    JsonNode pulledPayload(String token, ObjectNode event) {
        JsonNode page = SalespersonPullTest.json(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", 0).queryParam("limit", 500).get("/v1/sync/pull")
                .then().statusCode(200).extract().asString());
        for (JsonNode e : page.get("events")) {
            if (e.get("id").asText().equals(event.get("id").asText())) {
                return e.get("payload");
            }
        }
        throw new AssertionError("event not pulled");
    }

    JsonNode storedPayload(ObjectNode event) {
        try (Connection c = database.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT payload::text FROM event WHERE id = ?::uuid")) {
            ps.setString(1, event.get("id").asText());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? SalespersonPullTest.json(rs.getString(1)) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void storedAndReturnedUnchangedToOwnerAndSalesperson() {
        ObjectNode mine = sale(owner, null, "7QX2-A-0001");
        ObjectNode theirs = sale(seller, null, "7qx2-b-0042");
        assertEquals(List.of(), reasons(push(ownerToken, mine)));
        assertEquals(List.of(), reasons(push(sellerToken, theirs)));
        for (String token : List.of(ownerToken, sellerToken)) {
            assertEquals("7QX2-A-0001", pulledPayload(token, mine).get("receipt_no").textValue());
            assertEquals("7qx2-b-0042", pulledPayload(token, theirs).get("receipt_no").textValue());
        }
    }

    @Test
    void anOldSaleHasNone() {
        ObjectNode old = sale(owner, null, null);
        ObjectNode nulled = sale(owner, null, Fixtures.JSON.nullNode());
        assertEquals(List.of(), reasons(push(ownerToken, old)));
        assertEquals(List.of(), reasons(push(ownerToken, nulled)));
        for (String token : List.of(ownerToken, sellerToken)) {
            assertFalse(pulledPayload(token, old).has("receipt_no"));
            assertEquals(true, pulledPayload(token, nulled).get("receipt_no").isNull());
        }
    }

    @Test
    void badCharactersAndWrongTypesAreRefused() {
        List<Object> bad = new ArrayList<>(List.of("", "7QX2 A 0001", "7QX2_A_0001", "7QX2/A/0001", "7QX2-Á-0001",
                "7QX2-A-0001\n", "٣٣٣٣"));
        bad.add(Fixtures.JSON.getNodeFactory().numberNode(1));
        bad.add(Fixtures.JSON.createObjectNode().put("code", "7QX2"));
        bad.add(Fixtures.JSON.createArrayNode().add("7QX2"));
        for (Object value : bad) {
            ObjectNode e = sale(owner, null, value);
            assertEquals(List.of("invalid"), reasons(push(ownerToken, e)), String.valueOf(value));
            assertEquals(null, storedPayload(e));
        }
    }

    @Test
    void aTwoLetterPhoneLetterWithAFiveDigitCounterIsAccepted() {
        ObjectNode e = sale(seller, null, "ABCD-AB-10000");
        assertEquals(List.of(), reasons(push(sellerToken, e)));
        assertEquals("ABCD-AB-10000", storedPayload(e).get("receipt_no").textValue());
        assertEquals("ABCD-AB-10000", pulledPayload(ownerToken, e).get("receipt_no").textValue());
    }

    @Test
    void twentyFourCharactersAreAcceptedAndTwentyFiveRefused() {
        assertEquals(List.of(), reasons(push(ownerToken, sale(owner, null, "A".repeat(24)))));
        assertEquals(List.of("invalid"), reasons(push(sellerToken, sale(seller, null, "A".repeat(25)))));
    }

    @Test
    void aRetryOfTheSameSaleIsAcceptedAndADifferentNumberIsAConflict() {
        UUID milo = item(900);
        for (ObjectNode e : List.of(sale(owner, milo, "7QX2-A-0002"), sale(seller, milo, "7QX2-B-0002"))) {
            String token = e.get("actorId").asText().equals(owner.toString()) ? ownerToken : sellerToken;
            assertEquals(List.of(), reasons(push(token, e)));
            JsonNode again = push(token, e.deepCopy());
            assertEquals(List.of(), reasons(again), "a retry is accepted");
            assertEquals(List.of(e.get("id").asText()), SalespersonCostStampTest.textList(again.get("acceptedIds")));
            ObjectNode changed = e.deepCopy();
            ((ObjectNode) changed.get("payload")).put("receipt_no", "7QX2-B-0003");
            assertEquals(List.of("conflict"), reasons(push(token, changed)));
        }
    }

    @Test
    void aSalespersonSaleWithANumberIsStillStampedWithTheCost() {
        UUID milo = item(900);
        ObjectNode e = sale(seller, milo, "7QX2-B-0007");
        assertEquals(List.of(), reasons(push(sellerToken, e)));
        JsonNode stored = storedPayload(e);
        assertEquals("7QX2-B-0007", stored.get("receipt_no").textValue());
        ArrayNode lines = (ArrayNode) SalespersonPullTest.json(stored.get("items_json").asText());
        assertEquals(900, lines.get(0).get("cost_at_sale_pesewas").asLong());
        assertEquals("7QX2-B-0007", pulledPayload(ownerToken, e).get("receipt_no").textValue());
    }

    @Test
    void theLogsHoldNoReceiptNumberOrCost() {
        UUID milo = item(987_651);
        ObjectNode e = sale(seller, milo, "ZQ9X-B-0042");
        push(sellerToken, e);
        push(sellerToken, e.deepCopy());
        ObjectNode changed = e.deepCopy();
        ((ObjectNode) changed.get("payload")).put("receipt_no", "ZQ9X-B-0043");
        push(sellerToken, changed); // a conflict, which is logged
        push(sellerToken, sale(seller, milo, "ZQ9X B 0044")); // refused
        assertFalse(logLines.isEmpty(), "the conflict was logged");
        for (String l : logLines) {
            for (String value : List.of("ZQ9X", "987651")) {
                assertFalse(l.contains(value), "a receipt number or cost reached the log: " + l);
            }
        }
    }
}
