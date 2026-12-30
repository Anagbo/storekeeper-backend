package com.storekeeper.api.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** V25 on a database of its own that holds shops, an item, a customer and a sale already. */
@QuarkusTest
class PriceLevelMigrationTest {

    static final String LEVEL = "INSERT INTO thing (id, shop_id, kind, data, field_clock, updated_at) "
            + "VALUES (?, ?, 'priceLevel', ?::jsonb, '{}', now())";
    static final String PRICE = "INSERT INTO thing (id, shop_id, kind, data, field_clock, updated_at) "
            + "VALUES (?, ?, 'itemPrice', ?::jsonb, '{}', now())";

    @Inject
    AgroalDataSource database;

    @ConfigProperty(name = "quarkus.datasource.password")
    String databasePassword;

    interface Work {
        void run(Connection c, PGSimpleDataSource source) throws SQLException;
    }

    /** A new empty database, dropped afterwards. */
    static void onFreshDatabase(AgroalDataSource database, String databasePassword, Work work) throws SQLException {
        String name = "migration_test_"+ UUID.randomUUID().toString().replace("-", "");
        try (Connection c = database.getConnection(); Statement admin = c.createStatement()) {
            PGSimpleDataSource fresh = new PGSimpleDataSource();
            fresh.setUrl(c.getMetaData().getURL());
            fresh.setDatabaseName(name);
            fresh.setUser(c.getMetaData().getUserName());
            fresh.setPassword(databasePassword);
            admin.execute("CREATE DATABASE " + name + " TEMPLATE template0");
            try {
                try (Connection own = fresh.getConnection()) {
                    work.run(own, fresh);
                }
            } finally {
                admin.execute("DROP DATABASE " + name);
            }
        }
    }

    @Test
    void everyExistingShopGetsOneBaseLevelAndItsRecordsStayAsTheyWere() throws SQLException {
        onFreshDatabase(database, databasePassword, (c, source) -> {
            Flyway.configure().dataSource(source).target("24").load().migrate();
            UUID shop = UUID.randomUUID();
            UUID other = UUID.randomUUID();
            for (UUID id : List.of(shop, other)) {
                run(c, "INSERT INTO shop (id, name, created_at) VALUES (?, 'Shop', '2026-12-01T10:00:00.123Z')", id);
            }
            String thing = "INSERT INTO thing (id, shop_id, kind, data, field_clock, updated_at) "
                    + "VALUES (?, ?, ?, ?::jsonb, '{}', now())";
            run(c, thing, UUID.randomUUID(), shop, "product", "{\"name\": \"Milo\", \"defaultPricePesewas\": 1200}");
            run(c, thing, UUID.randomUUID(), shop, "customer", "{\"name\": \"Ama\"}");
            run(c, "INSERT INTO event (id, shop_id, device_id, actor_id, type, v, payload, created_at) "
                    + "VALUES (?, ?, ?, ?, 'transaction', 1, ?::jsonb, now())", UUID.randomUUID(), shop,
                    UUID.randomUUID(), UUID.randomUUID(),
                    "{\"type\": \"sale\", \"items_json\": \"[{\\\"unitPricePesewas\\\":1200}]\"}");
            String records = "SELECT id || ' ' || seq || ' ' || data FROM thing WHERE kind <> 'priceLevel' "
                    + "UNION ALL SELECT id || ' ' || seq || ' ' || payload FROM event ORDER BY 1";
            List<String> before = list(c, records);
            assertEquals(3, before.size());

            Flyway.configure().dataSource(source).load().migrate();

            assertEquals(before, list(c, records), "no item, customer or sale is changed");
            String base = "SELECT id::text FROM thing WHERE kind = 'priceLevel' AND shop_id = '" + shop + "'";
            assertEquals(list(c, "SELECT base_price_level_id('" + shop + "')::text"), list(c, base));
            assertEquals(List.of("2"), list(c, "SELECT count(*) FROM thing WHERE kind = 'priceLevel'"));
            assertEquals(List.of("t t 1796119200123"), list(c, "SELECT concat_ws(' ', "
                    + "data = '{\"name\": null, \"isBase\": true, \"sort\": 0, \"archivedAt\": null, "
                    + "\"createdAt\": 1796119200123}'::jsonb, "
                    + "(SELECT count(*) FROM jsonb_object_keys(field_clock)) = 5, data->>'createdAt') "
                    + "FROM thing WHERE kind = 'priceLevel' AND shop_id = '" + shop + "'"));
            assertEquals(List.of("t"), list(c, "SELECT min(seq) FILTER (WHERE kind = 'priceLevel') > "
                    + "max(seq) FILTER (WHERE kind <> 'priceLevel') FROM thing"),
                    "a phone that pulled everything still gets the level");
        });
    }

    @Test
    void theBaseLevelsIdIsAUuidMadeFromTheShopsId() throws SQLException {
        try (Connection c = database.getConnection()) {
            String of = "SELECT base_price_level_id('%s')::text";
            String a = list(c, of.formatted("0193a8c0-0000-7000-8000-0000000000a1")).get(0);
            assertEquals(a, list(c, of.formatted("0193A8C0-0000-7000-8000-0000000000A1")).get(0));
            assertNotEquals(a, list(c, of.formatted("0193a8c0-0000-7000-8000-0000000000a2")).get(0));
            for (int i = 0; i < 50; i++) {
                UUID id = UUID.fromString(list(c, of.formatted(UUID.randomUUID())).get(0));
                assertEquals(3, id.version());
                assertEquals(2, id.variant());
            }
        }
    }

    @Test
    void theDatabaseItselfRefusesWhatPushRefuses() throws SQLException {
        try (Connection c = database.getConnection()) {
            UUID shop = UUID.randomUUID();
            run(c, "INSERT INTO shop (id, name) VALUES (?, 'Shop')", shop);
            run(c, "SELECT create_base_price_level(?)", shop);
            refused(c, "23505", LEVEL, UUID.randomUUID(), shop, "{\"isBase\": true}");
            String base = "UPDATE thing SET %s WHERE shop_id = ? AND kind = 'priceLevel'";
            refused(c, "23514", base.formatted("data = data || '{\"name\": \"Retail\"}'"), shop);
            refused(c, "23514", base.formatted("data = data || '{\"archivedAt\": 1796025600000}'"), shop);
            refused(c, "23514", base.formatted("deleted_at = now()"), shop);

            refused(c, "23514", LEVEL, UUID.randomUUID(), shop, "{\"isBase\": false}");
            run(c, LEVEL, UUID.randomUUID(), shop, "{\"name\": \"Wholesale\", \"archivedAt\": 1796025600000}");
            run(c, LEVEL, UUID.randomUUID(), shop, "{\"name\": \"Wholesale\"}");
            refused(c, "23505", LEVEL, UUID.randomUUID(), shop, "{\"name\": \" wholeSALE \"}");

            String price = "{\"productId\": \"p\", \"priceLevelId\": \"l\", \"pricePesewas\": 1}";
            run(c, PRICE, UUID.randomUUID(), shop, price);
            refused(c, "23505", PRICE, UUID.randomUUID(), shop, price);
        }
    }

    /** Runs a statement, a SELECT too. */
    static void run(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.execute();
        }
    }

    static void refused(Connection c, String sqlState, String sql, Object... params) {
        assertEquals(sqlState, assertThrows(SQLException.class, () -> run(c, sql, params), sql).getSQLState(), sql);
    }

    static List<String> list(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }
}
