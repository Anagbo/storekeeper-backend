package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import com.storekeeper.api.access.TestTokens;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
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
 * rules_global.salesperson_cost_stamp: a salesperson's sale lines are stored with the item's cost
 * the server holds when it first receives the sale, once; an owner's sale is stored as sent.
 */
@QuarkusTest
class SalespersonCostStampTest {

    static final long CREATED = 1796025600120L;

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

    @Inject
    MeterRegistry metrics;

    @BeforeEach
    void listen() {
        // The app has no registry backend yet, so meters are no-ops; give the composite an in-memory one.
        if (metrics instanceof CompositeMeterRegistry composite
                && composite.getRegistries().stream().noneMatch(SimpleMeterRegistry.class::isInstance)) {
            composite.add(new SimpleMeterRegistry());
        }
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
    }

    @AfterEach
    void stop() {
        Logger.getLogger("").removeHandler(capture);
    }

    // --- Records ---

    /** An item of this shop, pushed by the owner, with {@code cost} (null: none). */
    UUID item(Long cost) {
        UUID id = UUID.randomUUID();
        assertEquals(List.of(), reasons(push(ownerToken, List.of(), List.of(itemChange(id, cost)))));
        return id;
    }

    ObjectNode itemChange(UUID id, Long cost) {
        ObjectNode t = Fixtures.record("things/product.json", shop);
        t.put("id", id.toString());
        t.put("deviceId", device.toString());
        t.put("at", at += 1000);
        ObjectNode changes = (ObjectNode) t.get("changes");
        changes.put("name", "Item " + id);
        if (cost == null) {
            changes.remove("cost_price_pesewas");
        } else {
            changes.put("cost_price_pesewas", cost);
        }
        return t;
    }

    static String line(UUID productId, String cost) {
        return "{\"productId\":" + (productId == null ? "null" : "\"" + productId + "\"")
                + ",\"name\":\"" + (productId == null ? "Other amount" : "Milo") + "\",\"quantityMilli\":1000,"
                + "\"unit\":\"piece\",\"unitPricePesewas\":1200,\"total_amount\":1200,\"cost_at_sale_pesewas\":" + cost + "}";
    }

    /** A sale of {@code type} made by {@code actor}, with these lines. */
    ObjectNode sale(UUID actor, String type, String... lines) {
        ObjectNode e = Fixtures.record("events/transaction.json", shop);
        e.put("deviceId", device.toString());
        e.put("actorId", actor.toString());
        e.put("createdAt", CREATED);
        ObjectNode p = (ObjectNode) e.get("payload");
        p.put("type", type);
        p.put("amountPesewas", 1200L * lines.length);
        p.put("total_amount", 1200L * lines.length);
        p.put("cashReceivedPesewas", 1200L * lines.length);
        p.put("items_json", "[" + String.join(",", lines) + "]");
        if (!type.equals("sale")) {
            p.put("paymentType", "credit");
            p.put("customer_name", "Ama");
        }
        return e;
    }

    // --- Wire ---

    JsonNode push(String token, List<ObjectNode> events, List<ObjectNode> things) {
        return SalespersonPullTest.push(token, Fixtures.batch(shop, device, events, things));
    }

    static List<String> reasons(JsonNode result) {
        List<String> out = new ArrayList<>();
        result.get("rejected").forEach(r -> out.add(r.get("reason").asText()));
        return out;
    }

    /** The lines of event {@code id} in {@code token}'s pull, parsed. */
    ArrayNode pulledLines(String token, String id) {
        JsonNode page = SalespersonPullTest.json(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", 0).queryParam("limit", 500).get("/v1/sync/pull")
                .then().statusCode(200).extract().asString());
        for (JsonNode e : page.get("events")) {
            if (e.get("id").asText().equals(id)) {
                return (ArrayNode) SalespersonPullTest.json(e.get("payload").get("items_json").asText());
            }
        }
        throw new AssertionError("event " + id + " not pulled");
    }

    /** The stored items_json of event {@code id}, or null when there is no such event. */
    String storedLines(String id) {
        try (Connection c = database.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT payload->>'items_json' FROM event WHERE id = ?::uuid")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    long storedSeq(String id) {
        try (Connection c = database.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT seq FROM event WHERE id = ?::uuid")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode cost(ArrayNode lines, int i) {
        return lines.get(i).get("cost_at_sale_pesewas");
    }

    ArrayNode stored(ObjectNode event) {
        return (ArrayNode) SalespersonPullTest.json(storedLines(event.get("id").asText()));
    }

    double lookups() {
        return metrics.counter("sync.push.cost.lookups").count();
    }

    // --- Tests ---

    @Test
    void aSalespersonsCashSaleGetsTheItemsCost() {
        UUID milo = item(900L);
        UUID free = item(0L);
        ObjectNode sale = sale(seller, "sale", line(milo, "null"), line(null, "null"), line(free, "null"));
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())));
        ArrayNode lines = stored(sale);
        assertEquals(900, cost(lines, 0).asLong());
        assertTrue(cost(lines, 1).isNull(), "the Other amount line has no item");
        assertTrue(cost(lines, 2).isIntegralNumber() && cost(lines, 2).asLong() == 0, "zero is a cost");
        assertEquals("Milo", lines.get(0).get("name").asText());
        assertEquals(1200, lines.get(0).get("unitPricePesewas").asLong());
    }

    @Test
    void creditAndInstallmentSalesGetItToo() {
        UUID milo = item(900L);
        for (String type : List.of("sale", "installment_sale", "installment_addon")) {
            ObjectNode sale = sale(seller, type, line(milo, "null"));
            assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())), type);
            assertEquals(900, cost(stored(sale), 0).asLong(), type);
        }
    }

    @Test
    void anOwnersSaleIsStoredAsSent() {
        UUID milo = item(900L);
        ObjectNode sale = sale(owner, "sale", line(milo, "null"), line(null, "null"));
        String sent = sale.get("payload").get("items_json").asText();
        assertEquals(List.of(), reasons(push(ownerToken, List.of(sale), List.of())));
        assertEquals(sent, storedLines(sale.get("id").asText()));
    }

    @Test
    void aCostSentByASalespersonIsStillRefusedAndNothingIsStored() {
        UUID milo = item(900L);
        ObjectNode sale = sale(seller, "sale", line(milo, "700"));
        assertEquals(List.of("owner_only"), reasons(push(sellerToken, List.of(sale), List.of())));
        assertNull(storedLines(sale.get("id").asText()));
    }

    @Test
    void aRepushAfterTheOwnerChangedTheCostKeepsTheFirstStamp() {
        UUID milo = item(900L);
        ObjectNode sale = sale(seller, "sale", line(milo, "null"));
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())));
        long seq = storedSeq(sale.get("id").asText());
        assertEquals(List.of(), reasons(push(ownerToken, List.of(), List.of(itemChange(milo, 1000L)))));

        JsonNode again = push(sellerToken, List.of(sale.deepCopy()), List.of());
        assertEquals(List.of(), reasons(again), "a retry is accepted, not a conflict");
        assertEquals(List.of(sale.get("id").asText()), textList(again.get("acceptedIds")));
        assertEquals(900, cost(stored(sale), 0).asLong());
        assertEquals(seq, storedSeq(sale.get("id").asText()), "the stored sale is not written again");

        // Different content under the same id is still a conflict.
        ObjectNode changed = sale.deepCopy();
        ((ObjectNode) changed.get("payload")).put("note", "changed");
        assertEquals(List.of("conflict"), reasons(push(sellerToken, List.of(changed), List.of())));
    }

    @Test
    void aSaleStoredWithoutACostStaysWithoutOneOnARepush() {
        UUID milo = item(null);
        ObjectNode sale = sale(seller, "sale", line(milo, "null"));
        String sent = sale.get("payload").get("items_json").asText();
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())));
        assertEquals(sent, storedLines(sale.get("id").asText()));
        assertEquals(List.of(), reasons(push(ownerToken, List.of(), List.of(itemChange(milo, 900L)))));
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale.deepCopy()), List.of())));
        assertEquals(sent, storedLines(sale.get("id").asText()), "a stored sale is never changed");
    }

    @Test
    void theSalespersonsPullHasNoCostAndTheOwnersHasTheStamp() {
        UUID milo = item(900L);
        ObjectNode sale = sale(seller, "sale", line(milo, "null"), line(null, "null"));
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())));
        String id = sale.get("id").asText();
        ArrayNode theirs = pulledLines(sellerToken, id);
        for (JsonNode l : theirs) {
            assertFalse(l.has("cost_at_sale_pesewas"), theirs.toString());
        }
        ArrayNode mine = pulledLines(ownerToken, id);
        assertEquals(900, cost(mine, 0).asLong());
        assertTrue(cost(mine, 1).isNull());
    }

    @Test
    void aSaleOfADeletedItemOrAnItemWithoutACostStaysNull() {
        UUID gone = item(900L);
        ObjectNode delete = itemChange(gone, 900L);
        ((ObjectNode) delete.get("changes")).put("deletedAt", at);
        assertEquals(List.of(), reasons(push(ownerToken, List.of(), List.of(delete))));
        UUID noCost = item(null);
        ObjectNode sale = sale(seller, "sale", line(gone, "null"), line(noCost, "null"), line(UUID.randomUUID(), "null"));
        String sent = sale.get("payload").get("items_json").asText();
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())));
        assertEquals(sent, storedLines(sale.get("id").asText()));
    }

    @Test
    void anotherShopsItemCostIsNeverUsed() {
        UUID otherShop = UUID.randomUUID();
        ObjectNode theirItem = itemChange(UUID.randomUUID(), 900L);
        theirItem.put("shopId", otherShop.toString());
        assertEquals(List.of(), reasons(SalespersonPullTest.push(TestTokens.token(owner, Role.OWNER, otherShop),
                Fixtures.batch(otherShop, device, List.of(), List.of(theirItem)))));
        ObjectNode sale = sale(seller, "sale", line(UUID.fromString(theirItem.get("id").asText()), "null"));
        String sent = sale.get("payload").get("items_json").asText();
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())));
        assertEquals(sent, storedLines(sale.get("id").asText()));
    }

    @Test
    void aBatchOf200SalesLooksTheCostsUpOnce() {
        List<UUID> items = List.of(item(100L), item(200L), item(300L), item(null));
        List<ObjectNode> sales = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            sales.add(sale(seller, "sale", line(items.get(i % 4), "null"), line(items.get((i + 1) % 4), "null")));
        }
        double before = lookups();
        assertEquals(List.of(), reasons(push(sellerToken, sales, List.of())));
        assertEquals(1.0, lookups() - before, "one cost query for the whole push");
        for (int i = 0; i < 200; i++) {
            ArrayNode lines = stored(sales.get(i));
            assertEquals(i % 4 == 3 ? null : (i % 4 + 1) * 100L, value(cost(lines, 0)), "sale " + i);
            assertEquals((i + 1) % 4 == 3 ? null : ((i + 1) % 4 + 1) * 100L, value(cost(lines, 1)), "sale " + i);
        }
        // An owner's push and a salesperson's push without item lines look nothing up.
        before = lookups();
        push(ownerToken, List.of(sale(owner, "sale", line(items.get(0), "null"))), List.of());
        push(sellerToken, List.of(sale(seller, "sale", line(null, "null"))), List.of());
        assertEquals(0.0, lookups() - before);
    }

    @Test
    void aFreePlanShopIsStampedWithTheCostItHolds() {
        UUID milo = item(900L); // set while on pilot
        TestPlans.put(owner, "free");
        ObjectNode sale = sale(seller, "sale", line(milo, "null"));
        assertEquals(List.of(), reasons(push(sellerToken, List.of(sale), List.of())));
        assertEquals(900, cost(stored(sale), 0).asLong());
    }

    @Test
    void theLogsHoldNoCostValue() {
        UUID milo = item(987_651L);
        ObjectNode sale = sale(seller, "sale", line(milo, "null"));
        push(sellerToken, List.of(sale), List.of());
        push(ownerToken, List.of(), List.of(itemChange(milo, 987_652L)));
        push(sellerToken, List.of(sale.deepCopy()), List.of());
        ObjectNode changed = sale.deepCopy();
        ((ObjectNode) changed.get("payload")).put("note", "changed");
        push(sellerToken, List.of(changed), List.of()); // a conflict, which is logged
        push(sellerToken, List.of(sale(seller, "sale", line(milo, "987653"))), List.of()); // refused
        assertFalse(logLines.isEmpty(), "the conflict was logged");
        for (String l : logLines) {
            for (String value : List.of("987651", "987652", "987653")) {
                assertFalse(l.contains(value), "a cost reached the log");
            }
        }
    }

    static Long value(JsonNode n) {
        return n == null || n.isNull() ? null : n.asLong();
    }

    static List<String> textList(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }
}
