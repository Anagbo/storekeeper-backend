package com.storekeeper.api.access;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * An owner's plan, read from the {@code plans} table: the capabilities it allows and its limits
 * (only those that are set; a missing limit is no limit). One plan covers all the owner's shops
 * and salespersons.
 */
public record Plan(String planId, Set<Capability> allowed, Map<String, Long> limits) {

    /** Refusal reason: the record kind or action needs a capability the plan does not allow. */
    public static final String NOT_IN_PLAN = "not_in_plan";

    /** Refusal reason: the action would go above one of the plan's limits. */
    public static final String LIMIT_REACHED = "limit_reached";

    /** The plan of every existing account: everything on, no limits. */
    public static final String PILOT = "pilot";

    /** The plan an owner falls back to when their plan has ended ({@code plan_ends_at} in the past). */
    public static final String FREE = "free";

    /** Limit names. Only the first two are enforced; the rest are reserved. */
    public static final String MAX_SALESPERSONS = "max_salespersons";
    public static final String MAX_SHOPS = "max_shops";
    public static final Set<String> LIMIT_NAMES =
            Set.of(MAX_SALESPERSONS, MAX_SHOPS, "history_days", "max_items", "max_customers");

    /**
     * {@code allowed} always includes {@link Capability#NEVER_REMOVED}: a plan can limit many
     * things, never selling or taking a debt payment, whatever its data says.
     */
    public Plan {
        EnumSet<Capability> all = EnumSet.copyOf(Capability.NEVER_REMOVED);
        all.addAll(allowed);
        allowed = Set.copyOf(all);
        limits = Map.copyOf(limits);
    }

    /** Effective capabilities: the role's AND the plan's. */
    public Set<Capability> effective(Role role) {
        EnumSet<Capability> out = EnumSet.noneOf(Capability.class);
        out.addAll(Capability.forRole(role));
        out.retainAll(allowed);
        return Set.copyOf(out);
    }

    /** True when the plan allows every one of {@code needed}. */
    public boolean allows(Set<Capability> needed) {
        return allowed.containsAll(needed);
    }

    /** Effective capabilities as wire names, in the order of {@link Capability}. */
    public List<String> effectiveNames(Role role) {
        return names(effective(role));
    }

    /**
     * The same for a viewer, whose owner decides whether they see profit: without it
     * {@link Capability#VIEW_PROFIT} is not theirs on any plan.
     */
    public List<String> effectiveNamesOfViewer(boolean seesProfit) {
        EnumSet<Capability> out = EnumSet.noneOf(Capability.class);
        out.addAll(effective(Role.VIEWER));
        if (!seesProfit) {
            out.remove(Capability.VIEW_PROFIT);
        }
        return names(out);
    }

    /** What the plan allows before the role is applied, as wire names in the order of {@link Capability}. */
    public List<String> allowedNames() {
        return names(allowed);
    }

    private static List<String> names(Set<Capability> of) {
        return Arrays.stream(Capability.values()).filter(of::contains).map(Capability::wireName).toList();
    }

    /** The limits sorted by name, for the session reply. */
    public Map<String, Long> sortedLimits() {
        return new TreeMap<>(limits);
    }
}
