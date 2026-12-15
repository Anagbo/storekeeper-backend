package com.storekeeper.api.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The salesperson cost stamp on its own: which snapshots it fills, and that nothing else moves. */
class SaleCostStampTest {

    static final String MILO = "0193a8c0-0000-7000-8000-000000000201";
    static final String BREAD = "0193a8c0-0000-7000-8000-000000000202";

    static ArrayNode lines(String json) {
        try {
            return (ArrayNode) Fixtures.JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String line(String productId, String snapshot) {
        return "{\"productId\":" + (productId == null ? "null" : "\"" + productId + "\"")
                + ",\"name\":\"Milo\",\"quantityMilli\":1000,\"unit\":\"piece\",\"unitPricePesewas\":1200,"
                + "\"total_amount\":1200" + (snapshot == null ? "" : ",\"cost_at_sale_pesewas\":" + snapshot) + "}";
    }

    @Test
    void anEmptySnapshotIsFilledWithTheItemsCost() {
        ArrayNode out = SaleCostStamp.fill(lines("[" + line(MILO, "null") + "]"), Map.of(MILO, 900L));
        assertEquals(900, out.get(0).get("cost_at_sale_pesewas").asLong());
        // An absent snapshot is empty too.
        out = SaleCostStamp.fill(lines("[" + line(MILO, null) + "]"), Map.of(MILO, 900L));
        assertEquals(900, out.get(0).get("cost_at_sale_pesewas").asLong());
    }

    @Test
    void aZeroCostIsACost() {
        ArrayNode out = SaleCostStamp.fill(lines("[" + line(MILO, "null") + "]"), Map.of(MILO, 0L));
        assertTrue(out.get(0).get("cost_at_sale_pesewas").isIntegralNumber());
        assertEquals(0, out.get(0).get("cost_at_sale_pesewas").asLong());
    }

    @Test
    void anItemWithNoCostStaysNull() {
        Map<String, Long> costs = new HashMap<>();
        costs.put(MILO, null);
        ArrayNode in = lines("[" + line(MILO, "null") + "," + line(BREAD, null) + "]");
        ArrayNode out = SaleCostStamp.fill(in, costs);
        assertEquals(in, out);
        assertTrue(out.get(0).get("cost_at_sale_pesewas").isNull());
        assertFalse(out.get(1).has("cost_at_sale_pesewas"), "an absent snapshot is not added as null");
    }

    @Test
    void theOtherAmountLineIsUntouched() {
        ArrayNode in = lines("[{\"productId\":null,\"name\":\"Other amount\",\"subtitle\":\"From Sell\","
                + "\"quantityMilli\":1000,\"unit\":\"piece\",\"unitPricePesewas\":900,\"total_amount\":900,"
                + "\"cost_at_sale_pesewas\":null},{\"name\":\"No id\",\"quantityMilli\":1000}]");
        assertEquals(in, SaleCostStamp.fill(in, Map.of(MILO, 900L, "null", 1L, "", 1L)));
    }

    @Test
    void aSnapshotWithAValueIsNeverReplaced() {
        ArrayNode in = lines("[" + line(MILO, "700") + "," + line(MILO, "0") + "]");
        assertEquals(in, SaleCostStamp.fill(in, Map.of(MILO, 900L)));
        // In the other spelling too: that line already has a snapshot.
        ArrayNode camel = lines("[{\"productId\":\"" + MILO + "\",\"costAtSalePesewas\":700}]");
        assertEquals(camel, SaleCostStamp.fill(camel, Map.of(MILO, 900L)));
    }

    @Test
    void unknownKeysAndTheirOrderArePreserved() {
        String in = "[{\"productId\":\"" + MILO + "\",\"zeta\":{\"a\":[1,2]},\"cost_at_sale_pesewas\":null,"
                + "\"stockAtSaleMilli\":4000,\"ratio\":1.50,\"flag\":true}]";
        assertEquals("[{\"productId\":\"" + MILO + "\",\"zeta\":{\"a\":[1,2]},\"cost_at_sale_pesewas\":900,"
                + "\"stockAtSaleMilli\":4000,\"ratio\":1.50,\"flag\":true}]", SaleCostStamp.stamp(in, Map.of(MILO, 900L)));
        // With no snapshot key, it is added last.
        assertEquals("[{\"productId\":\"" + MILO + "\",\"x\":\"y\",\"cost_at_sale_pesewas\":900}]",
                SaleCostStamp.stamp("[{\"productId\":\"" + MILO + "\",\"x\":\"y\"}]", Map.of(MILO, 900L)));
    }

    @Test
    void severalLinesEachGetTheirOwnItemsCost() {
        String in = "[" + line(MILO, "null") + "," + line(BREAD, "null") + "," + line(null, "null") + ","
                + line(MILO, null) + "," + line(BREAD, "300") + "]";
        ArrayNode out = lines(SaleCostStamp.stamp(in, Map.of(MILO, 900L, BREAD, 450L)));
        assertEquals(5, out.size());
        assertEquals(900, out.get(0).get("cost_at_sale_pesewas").asLong());
        assertEquals(450, out.get(1).get("cost_at_sale_pesewas").asLong());
        assertTrue(out.get(2).get("cost_at_sale_pesewas").isNull());
        assertEquals(900, out.get(3).get("cost_at_sale_pesewas").asLong());
        assertEquals(300, out.get(4).get("cost_at_sale_pesewas").asLong());
        assertEquals(Set.of(MILO, BREAD), SaleCostStamp.productIdsToFill(in));
        assertEquals(List.of(MILO, BREAD), List.copyOf(SaleCostStamp.productIdsToFill(in)));
    }

    @Test
    void theSameStringComesBackWhenNothingIsFilled() {
        String in = "[ " + line(MILO, "null") + " ]";
        assertSame(in, SaleCostStamp.stamp(in, Map.of()));
        assertSame(in, SaleCostStamp.stamp(in, Map.of(BREAD, 450L)));
        assertSame("not json", SaleCostStamp.stamp("not json", Map.of(MILO, 900L)));
        assertSame("{}", SaleCostStamp.stamp("{}", Map.of(MILO, 900L)));
    }

    @Test
    void aStoredSaleStampedAgainWithItsOwnSnapshotsIsTheSame() {
        String pushed = "[" + line(MILO, "null") + "," + line(null, "null") + "," + line(BREAD, null) + "]";
        String stored = SaleCostStamp.stamp(pushed, Map.of(MILO, 900L, BREAD, 0L));
        assertEquals(Map.of(MILO, 900L, BREAD, 0L), SaleCostStamp.snapshots(stored));
        assertEquals(stored, SaleCostStamp.stamp(pushed, SaleCostStamp.snapshots(stored)));
    }

    @Test
    void onlyAWholeNonNegativeNumberIsACost() {
        assertEquals(900L, SaleCostStamp.cost(Fixtures.JSON.getNodeFactory().numberNode(900)));
        assertEquals(0L, SaleCostStamp.cost(Fixtures.JSON.getNodeFactory().numberNode(0)));
        for (JsonNode n : List.<JsonNode>of(Fixtures.JSON.getNodeFactory().numberNode(-1),
                Fixtures.JSON.getNodeFactory().numberNode(9.5), Fixtures.JSON.getNodeFactory().textNode("900"),
                Fixtures.JSON.getNodeFactory().nullNode())) {
            assertNull(SaleCostStamp.cost(n), n.toString());
        }
        assertNull(SaleCostStamp.cost(null));
    }

    @Test
    void onlySalesThatAreNoReversalAreStamped() {
        JsonNode sale = lines("[{\"type\":\"sale\",\"items_json\":\"[]\"}]").get(0);
        assertTrue(SaleCostStamp.applies("transaction", null, sale));
        assertFalse(SaleCostStamp.applies("transaction", java.util.UUID.randomUUID(), sale));
        assertFalse(SaleCostStamp.applies("payment", null, sale));
        for (String type : List.of("installment_sale", "installment_addon")) {
            assertTrue(SaleCostStamp.applies("transaction", null,
                    lines("[{\"type\":\"" + type + "\",\"items_json\":\"[]\"}]").get(0)), type);
        }
        for (String type : List.of("income", "expense", "manual_debt", "income_reversal")) {
            assertFalse(SaleCostStamp.applies("transaction", null,
                    lines("[{\"type\":\"" + type + "\",\"items_json\":\"[]\"}]").get(0)), type);
        }
    }
}
