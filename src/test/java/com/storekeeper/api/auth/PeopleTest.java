package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** GET /v1/shops/{shopId}/people: a name for every person a record of the shop can name. */
@QuarkusTest
class PeopleTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    @Test
    void theOwnerAndTheViewerGetEveryoneARecordCanNameRemovedOnesIncluded() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        UUID shop = v.owner.shopId;
        String owner = PlansAuthTest.owner(v.owner).toString();
        String here = staff(v, "Kofi");
        String removed = staff(v, "Esi");
        String moved = staff(v, "Yaw");
        String movedWithoutARecord = staff(v, "Abena");
        String oldRemoval = staff(v, "Kwame");
        String movedSeller = staff(v, "Adjoa");
        event(shop, moved, null);
        event(shop, oldRemoval, null);
        event(shop, here, movedSeller); // soldBy only

        asOwner(v).post(path(v, removed) + "/remove").then().statusCode(204);
        for (String id : List.of(moved, movedWithoutARecord, movedSeller)) {
            asOwner(v).body(Map.of("toShopId", v.shop2.toString())).post(path(v, id) + "/move").then().statusCode(204);
        }
        // Removed before removals were recorded (V8): no staff_removal row, only the records are left.
        asOwner(v).post(path(v, oldRemoval) + "/remove").then().statusCode(204);
        sql("DELETE FROM staff_removal WHERE user_id = ?", UUID.fromString(oldRemoval));

        Map<String, String> expected = new TreeMap<>(Map.of(
                owner, "Ama owner false",
                here, "Kofi salesperson false",
                removed, "Esi salesperson true",
                moved, "Yaw salesperson true",
                oldRemoval, "Kwame salesperson true",
                movedSeller, "Adjoa salesperson true"));
        for (String token : List.of(v.ownerAccess, v.access())) {
            List<Map<String, Object>> people = people(token, shop).statusCode(200).extract().jsonPath().getList("");
            Map<String, String> got = new TreeMap<>();
            for (Map<String, Object> p : people) {
                assertEquals(Set.of("id", "name", "role", "removed"), p.keySet(), "names only");
                got.put((String) p.get("id"), p.get("name") + " " + p.get("role") + " " + p.get("removed"));
            }
            assertEquals(expected, got);
            assertEquals(owner, people.get(0).get("id"), "the owner first");
        }
        // In the other shop the two who moved are there now.
        people(v.access(), v.shop2).statusCode(200)
                .body("find { it.id == '" + moved + "' }.removed", equalTo(false));
    }

    @Test
    void aSalespersonAnotherShopAndNoTokenAreRefused() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        UUID shop = v.owner.shopId;
        StaffFixture other = StaffFixture.create(client);
        people(other.access, other.owner.shopId).statusCode(403).body("error", equalTo("forbidden"));
        people(v.access(), other.owner.shopId).statusCode(403).body("error", equalTo("forbidden"));
        people(other.owner.access(), shop).statusCode(403).body("error", equalTo("forbidden"));
        given().get("/v1/shops/" + shop + "/people").then().statusCode(401);
        // Taken off the shop: refused at once, although the token still lists it.
        sql("DELETE FROM membership WHERE user_id = ? AND shop_id = ?", v.userId, shop);
        people(v.access(), shop).statusCode(403).body("error", equalTo("forbidden"));
        people(v.access(), v.shop2).statusCode(200);
    }

    /** A restore push may carry any actorId: it never shows the name of someone in another owner's shop. */
    @Test
    void aStrangerNamedByARestoredRecordAndAnUnknownIdAreLeftOut() throws SQLException {
        ViewerFixture v = ViewerFixture.create(client);
        StaffFixture other = StaffFixture.create(client);
        event(v.owner.shopId, other.userId, null);
        event(v.owner.shopId, PlansAuthTest.owner(other.owner).toString(), other.userId);
        event(v.owner.shopId, UUID.randomUUID().toString(), null);
        people(v.access(), v.owner.shopId).statusCode(200)
                .body("id", equalTo(List.of(PlansAuthTest.owner(v.owner).toString())));
        // Also when that owner has removed them since.
        StaffEndpointsTest.remove(other.owner.access(), other.owner.shopId, other.userId).statusCode(204);
        people(v.access(), v.owner.shopId).statusCode(200)
                .body("id", equalTo(List.of(PlansAuthTest.owner(v.owner).toString())));
    }

    private static String path(ViewerFixture v, String userId) {
        return "/v1/shops/" + v.owner.shopId + "/staff/" + userId;
    }

    private static String staff(ViewerFixture v, String name) {
        return asOwner(v).body(Map.of("name", name, "phone", AuthClient.newPhone(), "tempPin", StaffFixture.TEMP_PIN))
                .post("/v1/shops/" + v.owner.shopId + "/staff").then().statusCode(201).extract().path("userId");
    }

    private static io.restassured.specification.RequestSpecification asOwner(ViewerFixture v) {
        return given().auth().oauth2(v.ownerAccess).contentType(ContentType.JSON);
    }

    private static ValidatableResponse people(String token, UUID shop) {
        return given().auth().oauth2(token).get("/v1/shops/" + shop + "/people").then();
    }

    private void event(UUID shop, String actor, String soldBy) throws SQLException {
        sql("""
                INSERT INTO event (id, shop_id, device_id, actor_id, sold_by, type, v, payload, created_at)
                VALUES (?, ?, ?, ?::uuid, ?::uuid, 'reminder', 1, '{}'::jsonb, ?)""", UUID.randomUUID(), shop,
                UUID.randomUUID(), actor, soldBy, Instant.now());
    }

    private void sql(String sql, Object... params) throws SQLException {
        try (Connection c = database.getConnection()) {
            Sql.update(c, sql, params);
        }
    }
}
