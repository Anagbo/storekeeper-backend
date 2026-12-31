package com.storekeeper.api.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The capability names and the role table, and that contract/capabilities.json says the same. */
class CapabilityTest {

    static final List<String> ALL = List.of("sell", "take_debt_payment", "view_today", "view_today_spent", "view_owed",
            "manage_customers", "delete_records", "add_manual_debt", "correct_debts", "view_items", "edit_items",
            "set_costs", "receive_stock", "count_stock", "record_expenses", "view_suppliers", "view_reports",
            "view_profit", "manage_staff", "manage_shops", "change_shop_settings", "acknowledge_attention",
            "choose_palette", "choose_export_look", "invoices", "manage_price_levels", "change_sale_price_level",
            "view_all_shops", "view_changes", "manage_viewers", "upload_stock", "record_returns", "undo_returns");

    static final List<String> SALESPERSON = List.of("sell", "take_debt_payment", "view_today", "view_owed",
            "manage_customers", "view_items", "receive_stock", "invoices", "record_returns");

    static final List<String> VIEWER = List.of("view_today", "view_today_spent", "view_owed", "view_items",
            "view_suppliers", "view_reports", "view_profit", "view_all_shops", "view_changes");

    @Test
    void theNamesAreExactlyThese() {
        assertEquals(33, ALL.size());
        assertEquals(ALL, Arrays.stream(Capability.values()).map(Capability::wireName).toList());
        for (String name : ALL) {
            assertEquals(name, Capability.fromWireName(name).orElseThrow().wireName());
        }
        assertTrue(Capability.fromWireName("SELL").isEmpty(), "names are lower case");
        assertTrue(Capability.fromWireName("fly").isEmpty());
        assertTrue(Capability.fromWireName(null).isEmpty());
    }

    @Test
    void everyCapabilityForEachRole() {
        for (Capability c : Capability.values()) {
            assertTrue(Capability.forRole(Role.OWNER).contains(c), "owner " + c);
            assertEquals(SALESPERSON.contains(c.wireName()), Capability.forRole(Role.SALESPERSON).contains(c),
                    "salesperson " + c);
            assertEquals(VIEWER.contains(c.wireName()), Capability.forRole(Role.VIEWER).contains(c), "viewer " + c);
        }
        assertEquals(9, SALESPERSON.size());
        assertEquals(9, VIEWER.size());
        Plan pilot = Plans.parse(Plan.PILOT, "\"all\"", "{}");
        assertEquals(ALL, pilot.effectiveNames(Role.OWNER));
        assertEquals(SALESPERSON, pilot.effectiveNames(Role.SALESPERSON));
        assertEquals(VIEWER, pilot.effectiveNames(Role.VIEWER));
    }

    @Test
    void theContractFileSaysTheSame() throws IOException {
        JsonNode f;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("contract/capabilities.json")) {
            f = new ObjectMapper().readTree(in);
        }
        assertEquals(ALL, texts(f.get("capabilities")));
        assertEquals("all", f.at("/roles/owner").asText());
        assertEquals(SALESPERSON, texts(f.at("/roles/salesperson")));
        assertEquals(VIEWER, texts(f.at("/roles/viewer")));
        assertEquals(Arrays.stream(Role.values()).map(Role::claim).toList(), names(f.get("roles")));
        assertEquals(Set.copyOf(texts(f.get("neverRemovedByAPlan"))),
                Set.copyOf(Capability.NEVER_REMOVED.stream().map(Capability::wireName).toList()));
        List<String> limits = new ArrayList<>(texts(f.at("/limits/enforced")));
        limits.addAll(texts(f.at("/limits/reserved")));
        assertEquals(Plan.LIMIT_NAMES, Set.copyOf(limits));
        assertEquals(Set.of(Plan.NOT_IN_PLAN, Plan.LIMIT_REACHED), Set.copyOf(names(f.get("reasons"))));
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private static List<String> names(JsonNode object) {
        List<String> out = new ArrayList<>();
        object.fieldNames().forEachRemaining(out::add);
        return out;
    }
}
