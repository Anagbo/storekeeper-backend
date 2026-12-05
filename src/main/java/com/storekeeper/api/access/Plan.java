package com.storekeeper.api.access;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * An owner's plan, read from the {@code plans} table: the capabilities it allows and its limits
 * (only those that are set; a missing limit is no limit). One plan covers all the owner's shops
 * and salespersons.
 */
public record Plan(String planId, Set<Capability> allowed, Map<String, Long> limits) {

    /** The plan of every existing account: everything on, no limits. */
    public static final String PILOT = "pilot";

    /** Limit names. Only the first two are enforced; the rest are reserved. */
    public static final String MAX_SALESPERSONS = "max_salespersons";
    public static final String MAX_SHOPS = "max_shops";
    public static final Set<String> LIMIT_NAMES =
            Set.of(MAX_SALESPERSONS, MAX_SHOPS, "history_days", "max_items", "max_customers");

    public Plan {
        allowed = Set.copyOf(allowed);
        limits = Map.copyOf(limits);
    }

    /** The limits sorted by name, for the session reply. */
    public Map<String, Long> sortedLimits() {
        return new TreeMap<>(limits);
    }
}
