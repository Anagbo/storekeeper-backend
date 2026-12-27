package com.storekeeper.api.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class SyncTypesTest {

    @Test
    void listsMatchTheContract() {
        assertEquals(Set.of("transaction", "payment", "reminder", "signature", "stockEvent", "attentionAck"),
                SyncTypes.EVENT_TYPES);
        assertEquals(Set.of("product", "customer", "supplier", "debt", "shop", "priceLevel", "itemPrice"),
                SyncTypes.THING_KINDS);
    }

    @Test
    void anythingElseIsRejected() {
        assertTrue(SyncTypes.isEventType("payment"));
        assertFalse(SyncTypes.isEventType("Payment"));
        assertFalse(SyncTypes.isEventType("reviewFlag"));
        assertFalse(SyncTypes.isEventType(null));
        assertTrue(SyncTypes.isThingKind("debt"));
        assertFalse(SyncTypes.isThingKind("settings"));
        assertFalse(SyncTypes.isThingKind(null));
    }
}
