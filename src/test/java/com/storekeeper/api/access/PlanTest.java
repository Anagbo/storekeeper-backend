package com.storekeeper.api.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Effective capabilities = role AND plan; selling is never removed. */
class PlanTest {

    @Test
    void effectiveIsTheRoleAndThePlan() {
        Plan p = Plans.parse("t", "[\"view_reports\", \"receive_stock\", \"view_today\"]", "{}");
        assertEquals(Set.of(Capability.SELL, Capability.TAKE_DEBT_PAYMENT, Capability.MANAGE_STAFF,
                Capability.VIEW_REPORTS, Capability.RECEIVE_STOCK, Capability.VIEW_TODAY), p.effective(Role.OWNER));
        assertEquals(Set.of(Capability.SELL, Capability.TAKE_DEBT_PAYMENT, Capability.RECEIVE_STOCK,
                Capability.VIEW_TODAY), p.effective(Role.SALESPERSON));
    }

    @Test
    void sellingIsNeverRemovedByAPlan() {
        for (String caps : new String[] {"[]", "[\"view_reports\"]"}) {
            Plan p = Plans.parse("t", caps, "{}");
            for (Role role : Role.values()) {
                // The role still limits: a salesperson never had manage_staff.
                Set<Capability> expected = new java.util.HashSet<>(Capability.NEVER_REMOVED);
                expected.retainAll(Capability.forRole(role));
                assertTrue(p.effective(role).containsAll(expected), caps + " " + role);
            }
            assertTrue(p.allows(Set.of(Capability.SELL, Capability.TAKE_DEBT_PAYMENT, Capability.MANAGE_STAFF)));
            assertFalse(p.allows(Set.of(Capability.SELL, Capability.RECORD_EXPENSES)));
        }
        Plan direct = new Plan("t", Set.of(), Map.of());
        assertEquals(Capability.NEVER_REMOVED, direct.allowed());
    }

    @Test
    void aPlanThatListsNoManageStaffStillGivesItToAnOwner() {
        assertEquals(Set.of(Capability.SELL, Capability.TAKE_DEBT_PAYMENT, Capability.MANAGE_STAFF),
                Capability.NEVER_REMOVED);
        Plan p = Plans.parse("t", "[\"view_today\"]", "{}");
        assertFalse(p.allowed().contains(Capability.VIEW_REPORTS));
        assertTrue(p.effective(Role.OWNER).contains(Capability.MANAGE_STAFF));
        assertTrue(p.allows(Set.of(Capability.MANAGE_STAFF)));
        assertFalse(p.effective(Role.SALESPERSON).contains(Capability.MANAGE_STAFF));
    }

    @Test
    void allIsEveryCapabilityAndChangesNothing() {
        Plan pilot = Plans.parse("pilot", "\"all\"", "{}");
        assertEquals(EnumSet.allOf(Capability.class), EnumSet.copyOf(pilot.effective(Role.OWNER)));
        assertEquals(Capability.SALESPERSON, pilot.effective(Role.SALESPERSON));
        assertEquals(Map.of(), pilot.limits());
    }

    @Test
    void limitsKeepOnlyKnownNames() {
        Plan p = Plans.parse("t", "\"all\"", "{\"max_shops\": 1, \"max_salespersons\": 3, \"other\": 2}");
        assertEquals(Map.of("max_shops", 1L, "max_salespersons", 3L), p.limits());
    }

    @Test
    void unknownCapabilityNamesAreNo() {
        Plan p = Plans.parse("t", "[\"fly\", \"view_reports\"]", "{}");
        assertEquals(Set.of(Capability.SELL, Capability.TAKE_DEBT_PAYMENT, Capability.MANAGE_STAFF,
                Capability.VIEW_REPORTS), p.allowed());
    }
}
