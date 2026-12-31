package com.storekeeper.api.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Starts PostgreSQL through Dev Services (Docker), lets Flyway run V1 at startup,
 * and checks that the core schema exists.
 */
@QuarkusTest
class SchemaMigrationTest {

    @Inject
    AgroalDataSource dataSource;

    @Test
    void coreTablesExist() throws SQLException {
        for (String table : List.of("shop", "app_user", "device", "event", "thing")) {
            assertTrue(exists("""
                    SELECT 1 FROM information_schema.tables
                    WHERE table_schema = 'public' AND table_name = ?""", table),
                    "missing table " + table);
        }
    }

    @Test
    void globalSeqSequenceExistsAndIsTheDefaultOnBothTables() throws SQLException {
        assertTrue(exists("""
                SELECT 1 FROM information_schema.sequences
                WHERE sequence_schema = 'public' AND sequence_name = ?""", "sync_seq"));
        for (String table : List.of("event", "thing")) {
            assertEquals("nextval('sync_seq'::regclass)", single("""
                    SELECT column_default FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = ? AND column_name = 'seq'""", table));
        }
    }

    @Test
    void shopSeqIndexesExist() throws SQLException {
        assertTrue(single("SELECT indexdef FROM pg_indexes WHERE indexname = ?", "event_shop_seq_idx")
                .contains("(shop_id, seq)"));
        assertTrue(single("SELECT indexdef FROM pg_indexes WHERE indexname = ?", "thing_shop_seq_idx")
                .contains("(shop_id, seq)"));
    }

    @Test
    void eventAndThingIdsHaveNoDefault() throws SQLException {
        for (String table : List.of("event", "thing")) {
            assertEquals("uuid", single("""
                    SELECT data_type FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = ? AND column_name = 'id'""", table));
            assertEquals(null, single("""
                    SELECT column_default FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = ? AND column_name = 'id'""", table));
        }
    }

    @Test
    void shopIdColumnsReferenceShop() throws SQLException {
        for (String table : List.of("membership", "event", "thing")) { // device has no shop_id since V6
            List<String> fks = list("""
                    SELECT ccu.table_name
                    FROM information_schema.table_constraints tc
                    JOIN information_schema.key_column_usage kcu
                      ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema
                    JOIN information_schema.constraint_column_usage ccu
                      ON tc.constraint_name = ccu.constraint_name AND tc.table_schema = ccu.table_schema
                    WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_name = ? AND kcu.column_name = 'shop_id'""",
                    table);
            assertFalse(fks.isEmpty(), table + ".shop_id has no foreign key");
            assertEquals("shop", fks.get(0));
        }
    }

    @Test
    void v2AlignsEventAndThingWithTheContract() throws SQLException {
        String column = """
                SELECT is_nullable || ' ' || data_type FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name || '.' || column_name = ?""";
        assertEquals("NO uuid", single(column, "event.actor_id"));
        assertEquals("NO jsonb", single(column, "thing.field_clock"));
        assertEquals("NO timestamp with time zone", single(column, "thing.updated_at"));
        assertTrue(list(column, "thing.clock").isEmpty(), "thing.clock should be renamed to field_clock");
        assertTrue(list("""
                SELECT tc.constraint_name FROM information_schema.table_constraints tc
                JOIN information_schema.key_column_usage kcu ON tc.constraint_name = kcu.constraint_name
                WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_name = 'event' AND kcu.column_name = ?""",
                "device_id").isEmpty(), "event.device_id should have no foreign key");
    }

    @Test
    void v3AddsSignInTables() throws SQLException {
        for (String table : List.of("membership", "refresh_token", "recovery_code")) {
            assertTrue(exists("""
                    SELECT 1 FROM information_schema.tables
                    WHERE table_schema = 'public' AND table_name = ?""", table), "missing table " + table);
        }
        String column = """
                SELECT is_nullable || ' ' || data_type FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name || '.' || column_name = ?""";
        assertTrue(list(column, "app_user.shop_id").isEmpty(), "app_user.shop_id is replaced by membership");
        assertEquals("NO integer", single(column, "app_user.failed_attempts"));
        assertEquals("YES timestamp with time zone", single(column, "app_user.locked_until"));
        assertEquals("NO timestamp with time zone", single(column, "refresh_token.absolute_expires_at"));
        assertTrue(exists("""
                SELECT 1 FROM information_schema.table_constraints
                WHERE table_name = 'app_user' AND constraint_type = 'UNIQUE' AND constraint_name = ?""",
                "app_user_phone_key"));
    }

    @Test
    void v6LinksDevicesToSeveralUsers() throws SQLException {
        String column = """
                SELECT is_nullable || ' ' || data_type FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name || '.' || column_name = ?""";
        assertTrue(list(column, "device.user_id").isEmpty(), "device.user_id is replaced by device_user");
        assertTrue(list(column, "device.shop_id").isEmpty(), "a device is not tied to one shop");
        assertEquals("NO uuid", single(column, "device_user.device_id"));
        assertEquals("NO uuid", single(column, "device_user.user_id"));
        assertEquals("NO timestamp with time zone", single(column, "device_user.last_login_at"));
    }

    @Test
    void v7KeepsAnAccountToOneRoleAndASalespersonToOneShop() throws SQLException {
        UUID shop1 = UUID.randomUUID();
        UUID shop2 = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID staff = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            for (UUID shop : List.of(shop1, shop2)) {
                run(c, "INSERT INTO shop (id, name) VALUES (?, 'Shop')", shop);
            }
            run(c, "INSERT INTO app_user (id, phone, pin_hash, role) VALUES (?, ?, 'x', 'owner')", owner, "t" + owner);
            run(c, "INSERT INTO app_user (id, phone, pin_hash, role) VALUES (?, ?, 'x', 'salesperson')", staff, "t" + staff);
            String member = "INSERT INTO membership (user_id, shop_id, role) VALUES (?, ?, ?)";
            run(c, member, owner, shop1, "owner");
            run(c, member, owner, shop2, "owner"); // several shops are fine for an owner
            run(c, member, staff, shop1, "salesperson");
            refused(c, "23505", member, staff, shop2, "salesperson");
            refused(c, "23503", member, staff, shop2, "owner");
            run(c, "DELETE FROM membership WHERE user_id = ? AND shop_id = ?", owner, shop2);
            refused(c, "23503", member, owner, shop2, "salesperson");
            refused(c, "23503", "UPDATE app_user SET role = 'salesperson' WHERE id = ?", owner);
        }
    }

    @Test
    void v9SeedsThePlansAndGivesEveryAccountPilot() throws SQLException {
        assertEquals(List.of("paid \"all\" {}", "pilot \"all\" {}"),
                list("SELECT plan_id || ' ' || capabilities::text || ' ' || limits::text FROM plans "
                        + "WHERE plan_id = ANY (string_to_array(?, ',')) ORDER BY plan_id", "pilot,paid"));
        // V13: free is everything the roles allow except reports, profit and costs, one salesperson, one shop.
        // V22 adds invoices to it, V26 the two price level names, V27 view_all_shops and upload_stock, V31 the two
        // return names (26 names).
        assertEquals(List.of("26 false {\"max_shops\": 1, \"max_salespersons\": 1}"),
                list("SELECT jsonb_array_length(capabilities) || ' ' "
                        + "|| jsonb_exists_any(capabilities, ARRAY['view_reports', 'view_profit', 'set_costs']) || ' ' || limits::text "
                        + "FROM plans WHERE plan_id = ?", "free"));
        UUID owner = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            run(c, "INSERT INTO app_user (id, phone, pin_hash, role) VALUES (?, ?, 'x', 'owner')", owner, "t" + owner);
            String id = "bad-" + UUID.randomUUID();
            String plan = "INSERT INTO plans (plan_id, capabilities, limits) VALUES (?, ?::jsonb, ?::jsonb)";
            refused(c, "23514", plan, id, "\"some\"", "{}");
            refused(c, "23514", plan, id, "[\"sell\", \"fly\"]", "{}");
            refused(c, "23514", plan, id, "\"all\"", "{\"max_shops\": 1.5}");
            refused(c, "23514", plan, id, "\"all\"", "{\"max_shops\": -1}");
            refused(c, "23514", plan, id, "\"all\"", "{\"max_shops\": \"1\"}");
            refused(c, "23514", plan, id, "\"all\"", "{\"max_phones\": 1}");
            run(c, plan, id, "[\"sell\"]", "{\"max_shops\": 1, \"max_items\": 0}");
            refused(c, "23503", "UPDATE app_user SET plan_id = 'gold' WHERE id = ?", owner);
        }
        assertEquals("pilot", single("SELECT plan_id FROM app_user WHERE id = ?::uuid", owner.toString()));
    }

    @Test
    void v21LetsAPlanListTheTwoLooksAndLeavesFreeWithoutThem() throws SQLException {
        assertEquals("false", single("SELECT jsonb_exists_any(capabilities, "
                + "ARRAY['choose_palette', 'choose_export_look'])::text FROM plans WHERE plan_id = ?", "free"));
        try (Connection c = dataSource.getConnection()) {
            String plan = "INSERT INTO plans (plan_id, capabilities) VALUES (?, ?::jsonb)";
            run(c, plan, "looks-" + UUID.randomUUID(), "[\"sell\", \"choose_palette\", \"choose_export_look\"]");
            refused(c, "23514", plan, "bad-" + UUID.randomUUID(), "[\"choose_palette\", \"choose_font\"]");
            refused(c, "23514", plan, "bad-" + UUID.randomUUID(), "\"some\"");
        }
    }

    @Test
    void v31LetsAPlanListTheReturnNamesAndGivesThemToFree() throws SQLException {
        assertEquals("true", single("SELECT (capabilities @> '[\"record_returns\", \"undo_returns\"]'::jsonb)::text "
                + "FROM plans WHERE plan_id = ?", "free"));
        try (Connection c = dataSource.getConnection()) {
            String plan = "INSERT INTO plans (plan_id, capabilities) VALUES (?, ?::jsonb)";
            run(c, plan, "returns-" + UUID.randomUUID(), "[\"record_returns\", \"undo_returns\"]");
            refused(c, "23514", plan, "bad-" + UUID.randomUUID(), "[\"record_returns\", \"undo_return\"]");
        }
    }

    @Test
    void v22LetsAPlanListInvoicesAndGivesItToFree() throws SQLException {
        assertEquals("true", single("SELECT (capabilities @> '[\"invoices\"]'::jsonb)::text FROM plans "
                + "WHERE plan_id = ?", "free"));
        try (Connection c = dataSource.getConnection()) {
            String plan = "INSERT INTO plans (plan_id, capabilities) VALUES (?, ?::jsonb)";
            run(c, plan, "invoices-" + UUID.randomUUID(), "[\"sell\", \"choose_export_look\", \"invoices\"]");
            refused(c, "23514", plan, "bad-" + UUID.randomUUID(), "[\"invoices\", \"invoice\"]");
        }
    }

    @Test
    void v26LetsAPlanListThePriceLevelNamesAndGivesThemToFree() throws SQLException {
        assertEquals("true", single("SELECT (capabilities @> "
                + "'[\"manage_price_levels\", \"change_sale_price_level\"]'::jsonb)::text FROM plans WHERE plan_id = ?",
                "free"));
        try (Connection c = dataSource.getConnection()) {
            String plan = "INSERT INTO plans (plan_id, capabilities) VALUES (?, ?::jsonb)";
            run(c, plan, "levels-" + UUID.randomUUID(), "[\"manage_price_levels\", \"change_sale_price_level\"]");
            refused(c, "23514", plan, "bad-" + UUID.randomUUID(), "[\"manage_price_level\"]");
        }
    }

    private static void run(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    private static void refused(Connection c, String sqlState, String sql, Object... params) {
        assertEquals(sqlState, assertThrows(SQLException.class, () -> run(c, sql, params)).getSQLState());
    }

    private boolean exists(String sql, String param) throws SQLException {
        return !list(sql, param).isEmpty();
    }

    private String single(String sql, String param) throws SQLException {
        List<String> rows = list(sql, param);
        assertEquals(1, rows.size(), "expected one row for " + param);
        return rows.get(0);
    }

    private List<String> list(String sql, String param) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
                return out;
            }
        }
    }
}
