package com.storekeeper.api.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** The owner-only list is a privacy rule: changing it must be a deliberate test change. */
class OwnerOnlyTest {

    @Test
    void productCostPriceIsHiddenInBothSpellings() {
        assertEquals(Set.of("costPricePesewas", "cost_price_pesewas"), OwnerOnly.thingFields("product"));
    }

    @Test
    void nothingElseIsOwnerOnlyUntilTheContractNamesIt() {
        assertEquals(Set.of("product"), OwnerOnly.THING_FIELDS.keySet());
        assertTrue(OwnerOnly.THING_KINDS.isEmpty());
        assertTrue(OwnerOnly.EVENT_TYPES.isEmpty());
        assertTrue(OwnerOnly.thingFields("customer").isEmpty());
    }

    @Test
    void everyListedKindAndTypeIsARealOne() {
        assertTrue(SyncTypes.THING_KINDS.containsAll(OwnerOnly.THING_FIELDS.keySet()));
        assertTrue(SyncTypes.THING_KINDS.containsAll(OwnerOnly.THING_KINDS));
        assertTrue(SyncTypes.EVENT_TYPES.containsAll(OwnerOnly.EVENT_TYPES));
    }
}
