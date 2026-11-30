package com.storekeeper.api.sync;

import java.util.Map;
import java.util.Set;

/**
 * Cache fields per thing kind (target-data-model.md section 14). Devices recompute
 * them from events, so the server never accepts them: push strips them (and counts
 * each one in the {@code sync.push.cache.stripped} metric) without rejecting the record.
 *
 * <p>{@code total_owed} is the debt's old balance name; the app is removing it, and it is
 * stripped until then so an old client cannot sync a stale balance.
 */
public final class CacheFields {

    public static final Map<String, Set<String>> BY_KIND = Map.of(
            "customer", Set.of("totalDebtPesewas"),
            "debt", Set.of("amountPesewas", "status", "installmentsRemaining", "totalInstallments",
                    "installmentPaymentCarryPesewas", "nextDueDate", "isInstallmentPlan", "total_owed"),
            "product", Set.of("onHandMilli"));

    private CacheFields() {
    }

    public static Set<String> forKind(String kind) {
        return BY_KIND.getOrDefault(kind, Set.of());
    }
}
