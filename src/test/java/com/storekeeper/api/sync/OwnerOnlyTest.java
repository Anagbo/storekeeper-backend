package com.storekeeper.api.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The owner-only list is a privacy rule: changing it must be a deliberate test change. */
class OwnerOnlyTest {

    static ObjectNode obj(String json) {
        try {
            return (ObjectNode) Fixtures.JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void listsMatchTheContract() {
        assertEquals(Map.of(
                "product", Set.of("cost_price_pesewas", "costPricePesewas"),
                "shop", Set.of("paystackPayoutNumber", "paystackPayoutNetwork")), OwnerOnly.THING_FIELDS);
        assertEquals(Map.of("stockEvent", Set.of("unitCostPesewas")), OwnerOnly.EVENT_FIELDS);
        assertEquals(Map.of("transaction", Set.of("cost_at_sale_pesewas")), OwnerOnly.LINE_FIELDS);
        assertEquals(Set.of("attentionAck"), OwnerOnly.EVENT_TYPES);
        assertEquals(Set.of("expense", "supplier_payment"), OwnerOnly.TRANSACTION_TYPES);
        assertEquals(Set.of("supplier"), OwnerOnly.THING_KINDS);
    }

    @Test
    void everyListedKindAndTypeIsARealOne() {
        assertTrue(SyncTypes.THING_KINDS.containsAll(OwnerOnly.THING_FIELDS.keySet()));
        assertTrue(SyncTypes.THING_KINDS.containsAll(OwnerOnly.THING_KINDS));
        assertTrue(SyncTypes.EVENT_TYPES.containsAll(OwnerOnly.EVENT_TYPES));
        assertTrue(SyncTypes.EVENT_TYPES.containsAll(OwnerOnly.EVENT_FIELDS.keySet()));
        assertTrue(SyncTypes.EVENT_TYPES.containsAll(OwnerOnly.LINE_FIELDS.keySet()));
    }

    @Test
    void attentionAckIsNotDeliveredToASalesperson() {
        assertFalse(OwnerOnly.salespersonSeesEvent("attentionAck", obj("{}")));
        assertTrue(OwnerOnly.salespersonSeesEvent("transaction", obj("{\"type\":\"sale\"}")));
        assertTrue(OwnerOnly.salespersonSeesThing("shop"));
    }

    @Test
    void productCostAndShopPayoutAreHiddenButMomoReceivingStays() {
        ObjectNode product = obj("{\"name\":\"Milo\",\"cost_price_pesewas\":900,\"costPricePesewas\":900,\"defaultPricePesewas\":1200}");
        ObjectNode clock = obj("{\"name\":{},\"cost_price_pesewas\":{},\"costPricePesewas\":{},\"defaultPricePesewas\":{}}");
        OwnerOnly.hideThingFields("product", product, clock);
        assertEquals(obj("{\"name\":\"Milo\",\"defaultPricePesewas\":1200}"), product);
        assertEquals(Set.of("name", "defaultPricePesewas"), Set.copyOf(iterable(clock)));

        ObjectNode shop = obj("{\"name\":\"Ama\",\"momoReceivingNumber\":\"0241234567\",\"momoReceivingNetwork\":\"MTN\","
                + "\"paystackPayoutNumber\":\"0201234567\",\"paystackPayoutNetwork\":\"VOD\"}");
        OwnerOnly.hideThingFields("shop", shop, obj("{}"));
        assertEquals(obj("{\"name\":\"Ama\",\"momoReceivingNumber\":\"0241234567\",\"momoReceivingNetwork\":\"MTN\"}"), shop);
    }

    @Test
    void costAtSaleIsRemovedFromEveryLineOfItemsJson() {
        ObjectNode payload = obj("{\"type\":\"sale\",\"total_amount\":3300,\"items_json\":"
                + "\"[{\\\"productId\\\":\\\"p1\\\",\\\"quantityMilli\\\":2000,\\\"unitPricePesewas\\\":1200,\\\"total_amount\\\":2400,\\\"cost_at_sale_pesewas\\\":900},"
                + "{\\\"name\\\":\\\"Other\\\",\\\"quantityMilli\\\":1000,\\\"unitPricePesewas\\\":900,\\\"total_amount\\\":900,\\\"cost_at_sale_pesewas\\\":null}]\"}");
        OwnerOnly.hideEventFields("transaction", payload);
        assertTrue(payload.get("items_json").isTextual(), "items_json stays a string");
        assertEquals("[{\"productId\":\"p1\",\"quantityMilli\":2000,\"unitPricePesewas\":1200,\"total_amount\":2400},"
                + "{\"name\":\"Other\",\"quantityMilli\":1000,\"unitPricePesewas\":900,\"total_amount\":900}]",
                payload.get("items_json").asText());
        assertEquals(3300, payload.get("total_amount").asInt());
        assertEquals("sale", payload.get("type").asText());
    }

    @Test
    void linesWithoutCostComeBackByteForByte() {
        String lines = "[ {\"name\": \"Bread\", \"quantityMilli\": 1000} ]";
        assertSame(lines, OwnerOnly.hideLineFields(lines, Set.of("cost_at_sale_pesewas")));
        ObjectNode payload = obj("{\"items_json\":\"[]\"}");
        OwnerOnly.hideEventFields("transaction", payload);
        assertEquals("[]", payload.get("items_json").asText());
    }

    @Test
    void unreadableItemsJsonIsDroppedRatherThanLeaked() {
        ObjectNode notJson = obj("{\"items_json\":\"[{\\\"cost_at_sale_pesewas\\\":900\"}");
        OwnerOnly.hideEventFields("transaction", notJson);
        assertNull(notJson.get("items_json"));
        ObjectNode notString = obj("{\"items_json\":[{\"cost_at_sale_pesewas\":900}]}");
        OwnerOnly.hideEventFields("transaction", notString);
        assertNull(notString.get("items_json"));
    }

    @Test
    void stockEventUnitCostIsHiddenAndOtherTypesAreUntouched() {
        ObjectNode stock = obj("{\"kind\":\"in\",\"signedQuantityMilli\":5000,\"unitCostPesewas\":850}");
        OwnerOnly.hideEventFields("stockEvent", stock);
        assertEquals(obj("{\"kind\":\"in\",\"signedQuantityMilli\":5000}"), stock);

        ObjectNode payment = obj("{\"amountPesewas\":1000,\"unitCostPesewas\":1,\"items_json\":\"[{\\\"cost_at_sale_pesewas\\\":1}]\"}");
        ObjectNode before = payment.deepCopy();
        OwnerOnly.hideEventFields("payment", payment);
        assertEquals(before, payment);
    }

    static java.util.List<String> iterable(ObjectNode n) {
        java.util.List<String> out = new java.util.ArrayList<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }
}
