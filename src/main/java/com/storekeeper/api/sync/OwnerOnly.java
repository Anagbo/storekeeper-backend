package com.storekeeper.api.sync;

import java.util.Map;
import java.util.Set;

/**
 * Data a salesperson device never receives on pull (design section 11:
 * "cost prices, profit inputs, backup and MoMo payout settings").
 *
 * <p>Only what target-data-model.md names is listed. The contract spells the
 * product cost price {@code cost_price_pesewas} (section 4) although sync names are
 * camelCase (section 1), so both spellings are hidden.
 *
 * <p>Not named in the contract yet, so not filtered (see the step 4 report): the cost
 * snapshot on sale lines inside transaction payloads (profit input), the MoMo and
 * payout settings (shop settings are not a synced thing kind), and backups (not a
 * synced record). No whole event type or thing kind is owner-only yet.
 */
public final class OwnerOnly {

    public static final Map<String, Set<String>> THING_FIELDS = Map.of(
            "product", Set.of("costPricePesewas", "cost_price_pesewas"));

    public static final Set<String> THING_KINDS = Set.of();

    public static final Set<String> EVENT_TYPES = Set.of();

    private OwnerOnly() {
    }

    public static Set<String> thingFields(String kind) {
        return THING_FIELDS.getOrDefault(kind, Set.of());
    }
}
