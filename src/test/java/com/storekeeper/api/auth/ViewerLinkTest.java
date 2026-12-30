package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The link between a viewer and the owner account, and a row for every shop, also one added later. */
@QuarkusTest
class ViewerLinkTest {

    final AuthClient client = new AuthClient();

    @Inject
    Viewers viewers;

    @Inject
    AgroalDataSource database;

    @Test
    void addingAViewerLinksHimToEveryShopOfTheOwnerAndNoOther() throws SQLException {
        AuthClient.Owner owner = client.newOwner();
        AuthClient.Owner other = client.newOwner();
        UUID second = addShop(owner);
        UUID viewer = add(owner, null);

        assertEquals(ids(owner.shopId, second), shopsOf(viewer));
        assertEquals(List.of(ownerId(owner) + " true true"), links(viewer), "active, and sees profit from the start");

        // A shop added later comes by itself; another owner's does not.
        UUID third = addShop(owner);
        addShop(other);
        assertEquals(ids(owner.shopId, second, third), shopsOf(viewer));
    }

    @Test
    void theSwitchMayBeOffFromTheStart() throws SQLException {
        AuthClient.Owner owner = client.newOwner();
        assertEquals(List.of(ownerId(owner) + " false true"), links(add(owner, false)));
    }

    /** Both wait for the owner's row, so whichever goes second sees what the first did. */
    @Test
    void aShopAndAViewerAddedAtTheSameMomentDoNotMissEachOther() throws Exception {
        for (boolean viewerFirst : List.of(true, false)) {
            AuthClient.Owner owner = client.newOwner();
            UUID shop = UUID.randomUUID();
            CompletableFuture<UUID> viewer;
            CompletableFuture<Integer> added;
            try (Connection c = database.getConnection()) {
                c.setAutoCommit(false);
                AuthService.lockOwner(c, ownerId(owner));
                if (viewerFirst) {
                    viewer = CompletableFuture.supplyAsync(() -> add(owner, null));
                    awaitWaiting(c, 1);
                    added = CompletableFuture.supplyAsync(() -> addShop(owner, shop));
                } else {
                    added = CompletableFuture.supplyAsync(() -> addShop(owner, shop));
                    awaitWaiting(c, 1);
                    viewer = CompletableFuture.supplyAsync(() -> add(owner, null));
                }
                awaitWaiting(c, 2);
                assertFalse(viewer.isDone() || added.isDone(), "both wait for the owner's row");
                c.rollback();
                c.setAutoCommit(true);
            }
            assertEquals(201, added.get(20, TimeUnit.SECONDS));
            assertEquals(ids(owner.shopId, shop), shopsOf(viewer.get(20, TimeUnit.SECONDS)),
                    viewerFirst ? "the viewer first" : "the shop first");
        }
    }

    /** Until that many calls wait for a lock; this test's database has no other. */
    private static void awaitWaiting(Connection c, int calls) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (Sql.one(c, "SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted", rs -> rs.getInt(1)) >= calls) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        throw new AssertionError("fewer than " + calls + " calls wait for the owner's row");
    }

    @Test
    void theDatabaseHoldsAViewerToOneOwnerAtATime() throws SQLException {
        AuthClient.Owner owner = client.newOwner();
        AuthClient.Owner other = client.newOwner();
        UUID viewer = add(owner, null);
        String link = "INSERT INTO viewer_link (id, owner_id, viewer_id, added_at, added_by) VALUES (?, ?, ?, now(), ?)";
        try (Connection c = database.getConnection()) {
            refused("23505", c, link, UUID.randomUUID(), ownerId(other), viewer, ownerId(other));
            // Neither end may be somebody else: a viewer is no owner and an owner no viewer.
            UUID free = UUID.randomUUID();
            Sql.update(c, "INSERT INTO app_user (id, phone, pin_hash, role) VALUES (?, ?, 'x', 'viewer')", free,
                    "test-" + free);
            refused("23503", c, link, UUID.randomUUID(), viewer, free, ownerId(owner));
            refused("23503", c, link, UUID.randomUUID(), ownerId(owner), ownerId(other), ownerId(owner));
            // Ended with a time and a name, or not at all.
            refused("23514", c, "UPDATE viewer_link SET removed_at = now() WHERE viewer_id = ?", viewer);
            assertEquals(1, Sql.update(c, "UPDATE viewer_link SET removed_at = now(), removed_by = owner_id "
                    + "WHERE viewer_id = ?", viewer));
            assertEquals(1, Sql.update(c, link, UUID.randomUUID(), ownerId(other), viewer, ownerId(other)));
        }
    }

    private static void refused(String state, Connection c, String sql, Object... params) {
        assertEquals(state, assertThrows(SQLException.class, () -> Sql.update(c, sql, params)).getSQLState());
    }

    private UUID add(AuthClient.Owner owner, Boolean seesProfit) {
        return viewers.add(ownerId(owner), new AuthApi.NewViewer("Nana", AuthClient.newPhone(),
                StaffFixture.TEMP_PIN, seesProfit));
    }

    private static UUID addShop(AuthClient.Owner owner) {
        UUID shop = UUID.randomUUID();
        assertEquals(201, addShop(owner, shop));
        return shop;
    }

    private static int addShop(AuthClient.Owner owner, UUID shop) {
        return given().auth().oauth2(owner.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", shop.toString(), "shopName", "Branch", "country", "GH"))
                .post("/v1/shops").statusCode();
    }

    private static UUID ownerId(AuthClient.Owner owner) {
        return PlansAuthTest.owner(owner);
    }

    private static Set<String> ids(UUID... ids) {
        Set<String> out = new TreeSet<>();
        for (UUID id : ids) {
            out.add(id + " viewer");
        }
        return out;
    }

    private Set<String> shopsOf(UUID viewer) throws SQLException {
        try (Connection c = database.getConnection()) {
            return new TreeSet<>(Sql.list(c, "SELECT shop_id || ' ' || role FROM membership WHERE user_id = ?",
                    rs -> rs.getString(1), viewer));
        }
    }

    /** Owner, switch and whether the link is active. */
    private List<String> links(UUID viewer) throws SQLException {
        try (Connection c = database.getConnection()) {
            return Sql.list(c, "SELECT owner_id || ' ' || sees_profit || ' ' || (removed_at IS NULL) FROM viewer_link "
                    + "WHERE viewer_id = ? ORDER BY added_at", rs -> rs.getString(1), viewer);
        }
    }
}
