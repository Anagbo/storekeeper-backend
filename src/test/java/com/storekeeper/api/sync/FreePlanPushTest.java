package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Push on the free plan (no set_costs): only a new or changed cost is refused; a record that
 * re-sends its unchanged cost, stock without a cost, sale cost snapshots and everything else go through.
 */
@QuarkusTest
class FreePlanPushTest {

    final UUID device = UUID.randomUUID();
    final UUID shop = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();

    FreePlanPushTest() {
        TestTokens.token(owner, Role.OWNER, shop);
    }

    @Test
    void aNewCostIsRefusedForTheOwnerToo() {
        free();
        assertEquals(List.of("not_in_plan"), reasons(push(List.of(), List.of(product(UUID.randomUUID(), 1200, 900)))));
        // Without a cost the same product is accepted.
        assertEquals(List.of(), reasons(push(List.of(), List.of(product(UUID.randomUUID(), 1200, null)))));
    }

    @Test
    void aChangedCostIsRefusedAndTheStoredOneStays() {
        UUID id = UUID.randomUUID();
        assertEquals(List.of(), reasons(push(List.of(), List.of(product(id, 1200, 900))))); // on pilot
        free();
        assertEquals(List.of("not_in_plan"), reasons(push(List.of(), List.of(product(id, 1200, 950)))));
        assertEquals(900, storedCost(id));
        // Clearing it is a change too.
        ObjectNode clear = thing(id, c -> c.putNull("cost_price_pesewas"));
        assertEquals(List.of("not_in_plan"), reasons(push(List.of(), List.of(clear))));
        assertEquals(900, storedCost(id));
    }

    @Test
    void anUnchangedCostResentWithAPriceEditIsAccepted() {
        UUID id = UUID.randomUUID();
        assertEquals(List.of(), reasons(push(List.of(), List.of(product(id, 1200, 900)))));
        free();
        // The whole record again, price changed, same cost: accepted.
        ObjectNode edit = product(id, 1500, 900);
        edit.put("at", edit.get("at").asLong() + 1000);
        assertEquals(List.of(), reasons(push(List.of(), List.of(edit))));
        // A null cost where none was ever set is no change either.
        assertEquals(List.of(), reasons(push(List.of(), List.of(product(UUID.randomUUID(), 1200, null)))));
    }

    /** The contract spells the cost cost_price_pesewas; the other spelling must mean the same cost. */
    @Test
    void theCostSpellingDoesNotMatter() {
        UUID id = UUID.randomUUID();
        assertEquals(List.of(), reasons(push(List.of(), List.of(product(id, 1200, 900))))); // fixture spelling, pilot
        free();
        ObjectNode same = product(id, 1500, null);
        ((ObjectNode) same.get("changes")).put("costPricePesewas", 900);
        same.put("at", same.get("at").asLong() + 1000);
        assertEquals(List.of(), reasons(push(List.of(), List.of(same))));
        ObjectNode other = product(id, 1500, null);
        ((ObjectNode) other.get("changes")).put("costPricePesewas", 950);
        other.put("at", other.get("at").asLong() + 2000);
        assertEquals(List.of("not_in_plan"), reasons(push(List.of(), List.of(other))));
        assertEquals(900, storedCost(id));
        // The fixture spelling with a changed cost is refused as before.
        assertEquals(List.of("not_in_plan"), reasons(push(List.of(), List.of(product(id, 1500, 950)))));
    }

    @Test
    void stockWithACostIsRefusedAndWithoutOneAccepted() {
        free();
        ObjectNode withCost = stock(p -> p.put("unitCostPesewas", 900));
        ObjectNode without = stock(p -> p.remove("unitCostPesewas"));
        assertEquals(List.of("not_in_plan"), reasons(push(List.of(withCost), List.of())));
        assertEquals(List.of(), reasons(push(List.of(without), List.of())));
    }

    @Test
    void aRetriedStockArrivalAlreadyStoredIsStillAccepted() {
        ObjectNode withCost = stock(p -> p.put("unitCostPesewas", 900));
        assertEquals(List.of(), reasons(push(List.of(withCost), List.of()))); // on pilot
        free();
        assertEquals(List.of(), reasons(push(List.of(withCost), List.of())));
    }

    @Test
    void sellingStaysAndASaleLineKeepsItsCostSnapshot() {
        free();
        ObjectNode sale = Fixtures.record("events/transaction.json", shop); // lines carry cost_at_sale_pesewas
        assertEquals(List.of(), reasons(push(List.of(sale), List.of())));
        ObjectNode payment = Fixtures.record("events/payment.json", shop);
        ObjectNode customer = Fixtures.record("things/customer.json", shop);
        ObjectNode expense = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) expense.get("payload")).put("type", "expense");
        assertEquals(List.of(), reasons(push(List.of(payment, expense), List.of(customer))));
    }

    @Test
    void anEndedPlanRefusesACostLikeFree() {
        TestPlans.endsIn(owner, "-1 minute");
        assertEquals(List.of("not_in_plan"), reasons(push(List.of(), List.of(product(UUID.randomUUID(), 1200, 900)))));
        TestPlans.endsIn(owner, "1 day");
        assertEquals(List.of(), reasons(push(List.of(), List.of(product(UUID.randomUUID(), 1200, 900)))));
    }

    @Test
    void pilotAcceptsCostsAsBefore() {
        UUID id = UUID.randomUUID();
        assertEquals(List.of(), reasons(push(List.of(stock(p -> p.put("unitCostPesewas", 900))),
                List.of(product(id, 1200, 900)))));
        assertEquals(List.of(), reasons(push(List.of(), List.of(product(id, 1200, 950)))));
    }

    // ---- helpers

    private void free() {
        TestPlans.put(owner, "free");
    }

    private ObjectNode thing(UUID id, Consumer<ObjectNode> changes) {
        ObjectNode t = Fixtures.record("things/product.json", shop);
        t.put("id", id.toString());
        ObjectNode c = (ObjectNode) t.get("changes");
        c.removeAll();
        changes.accept(c);
        return t;
    }

    /** A full product record (name, price, cost) as a phone re-sends it. */
    private ObjectNode product(UUID id, int price, Integer cost) {
        ObjectNode t = Fixtures.record("things/product.json", shop);
        t.put("id", id.toString());
        ObjectNode c = (ObjectNode) t.get("changes");
        c.put("defaultPricePesewas", price);
        if (cost == null) {
            c.remove("cost_price_pesewas");
        } else {
            c.put("cost_price_pesewas", cost);
        }
        return t;
    }

    private ObjectNode stock(Consumer<ObjectNode> payload) {
        ObjectNode e = Fixtures.record("events/stockEvent.json", shop);
        payload.accept((ObjectNode) e.get("payload"));
        return e;
    }

    private JsonNode push(List<ObjectNode> events, List<ObjectNode> things) {
        List<ObjectNode> mine = events.stream().map(e -> e.deepCopy().put("actorId", owner.toString())).toList();
        String body = given().auth().oauth2(TestTokens.unregistered(owner, Role.OWNER, shop))
                .contentType(ContentType.JSON).body(Fixtures.batch(shop, device, mine, things).toString())
                .post("/v1/sync/push").then().statusCode(200).extract().asString();
        try {
            return Fixtures.JSON.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> reasons(JsonNode res) {
        return res.get("rejected").findValuesAsText("reason");
    }

    private int storedCost(UUID id) {
        io.agroal.api.AgroalDataSource ds = io.quarkus.arc.Arc.container().instance(io.agroal.api.AgroalDataSource.class).get();
        try (java.sql.Connection c = ds.getConnection();
                java.sql.PreparedStatement ps = c.prepareStatement(
                        "SELECT (data->>'cost_price_pesewas')::int FROM thing WHERE id = ?")) {
            ps.setObject(1, id);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
