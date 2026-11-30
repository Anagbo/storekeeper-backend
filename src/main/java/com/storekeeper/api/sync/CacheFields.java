package com.storekeeper.api.sync;

import java.util.Map;
import java.util.Set;

/**
 * Cache fields per thing kind (target-data-model.md sections 5 and 12). Devices
 * recompute them from events, so the server never accepts them: push strips them
 * (and counts them in a metric) without rejecting the record.
 *
 * <p>Only fields the contract names are listed. Still unnamed in the contract: the
 * debt's stored balance and its plan progress (see the step 3 report).
 */
public final class CacheFields {

    public static final Map<String, Set<String>> BY_KIND = Map.of(
            "customer", Set.of("totalDebtPesewas"),
            "debt", Set.of("status", "installmentPaymentCarryPesewas"),
            "product", Set.of("onHandMilli"));

    private CacheFields() {
    }

    public static Set<String> forKind(String kind) {
        return BY_KIND.getOrDefault(kind, Set.of());
    }
}
