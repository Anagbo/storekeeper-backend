package com.storekeeper.api.db;

import static com.storekeeper.api.db.PriceLevelMigrationTest.list;
import static com.storekeeper.api.db.PriceLevelMigrationTest.refused;
import static com.storekeeper.api.db.PriceLevelMigrationTest.run;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** V27: the role viewer is accepted, and nothing changes for the owners and salespersons who exist. */
@QuarkusTest
class ViewerMigrationTest {

    static final String USER = "INSERT INTO app_user (id, phone, pin_hash, role) VALUES (?, ?, 'x', ?)";
    static final String MEMBER = "INSERT INTO membership (user_id, shop_id, role) VALUES (?, ?, ?)";

    @Inject
    AgroalDataSource database;

    @ConfigProperty(name = "quarkus.datasource.password")
    String databasePassword;

    @Test
    void theRowsOfOwnersAndSalespersonsStayAsTheyWere() throws SQLException {
        PriceLevelMigrationTest.onFreshDatabase(database, databasePassword, (c, source) -> {
            Flyway.configure().dataSource(source).target("26").load().migrate();
            UUID shop1 = shop(c);
            UUID shop2 = shop(c);
            UUID owner = user(c, "owner");
            UUID staff = user(c, "salesperson");
            run(c, MEMBER, owner, shop1, "owner");
            run(c, MEMBER, owner, shop2, "owner");
            run(c, MEMBER, staff, shop1, "salesperson");
            refused(c, "23514", USER, UUID.randomUUID(), "before", "viewer");
            String people = "SELECT to_jsonb(u)::text FROM app_user u UNION ALL SELECT to_jsonb(m)::text FROM membership m "
                    + "ORDER BY 1";
            List<String> before = list(c, people);
            assertEquals(5, before.size());

            Flyway.configure().dataSource(source).load().migrate();

            assertEquals(before, list(c, people), "no account and no membership is changed");
        });
    }

    @Test
    void aViewerMayHaveManyShopsAndIsNeverASeller() throws SQLException {
        try (Connection c = database.getConnection()) {
            UUID shop1 = shop(c);
            UUID shop2 = shop(c);
            UUID viewer = user(c, "viewer");
            run(c, MEMBER, viewer, shop1, "viewer");
            run(c, MEMBER, viewer, shop2, "viewer");
            refused(c, "23503", MEMBER, viewer, shop(c), "owner");
            refused(c, "23503", "UPDATE app_user SET role = 'owner' WHERE id = ?", viewer);

            UUID staff = user(c, "salesperson");
            run(c, MEMBER, staff, shop1, "salesperson");
            refused(c, "23505", MEMBER, staff, shop2, "salesperson");
            refused(c, "23514", USER, UUID.randomUUID(), "t" + UUID.randomUUID(), "admin");

            UUID device = UUID.randomUUID();
            run(c, "INSERT INTO device (id, name) VALUES (?, 'phone')", device);
            run(c, "INSERT INTO device_shop (device_id, shop_id, updated_at) VALUES (?, ?, now())", device, shop1);
            String seller = "INSERT INTO device_sellers (device_id, shop_id, seller_user_id, seller_role, updated_at) "
                    + "VALUES (?, ?, ?, ?, now())";
            refused(c, "23503", seller, device, shop1, viewer, "salesperson");
            refused(c, "23514", seller, device, shop1, viewer, "viewer");
        }
    }

    @Test
    void freeGetsTwoOfTheFourNewNamesAndAPlanMayListThemAll() throws SQLException {
        try (Connection c = database.getConnection()) {
            assertEquals(List.of("upload_stock", "view_all_shops"), list(c, "SELECT n FROM plans, "
                    + "jsonb_array_elements_text(capabilities) AS n WHERE plan_id = 'free' AND n IN "
                    + "('view_all_shops', 'view_changes', 'manage_viewers', 'upload_stock') ORDER BY n"));
            assertEquals(List.of("paid \"all\"", "pilot \"all\""), list(c,
                    "SELECT plan_id || ' ' || capabilities FROM plans WHERE plan_id IN ('pilot', 'paid') ORDER BY 1"));
            String plan = "INSERT INTO plans (plan_id, capabilities) VALUES (?, ?::jsonb)";
            run(c, plan, "viewers-" + UUID.randomUUID(),
                    "[\"view_all_shops\", \"view_changes\", \"manage_viewers\", \"upload_stock\"]");
            refused(c, "23514", plan, "bad-" + UUID.randomUUID(), "[\"manage_viewer\"]");
        }
    }

    private static UUID shop(Connection c) throws SQLException {
        UUID id = UUID.randomUUID();
        run(c, "INSERT INTO shop (id, name) VALUES (?, 'Shop')", id);
        return id;
    }

    private static UUID user(Connection c, String role) throws SQLException {
        UUID id = UUID.randomUUID();
        run(c, USER, id, "t" + id, role);
        return id;
    }
}
