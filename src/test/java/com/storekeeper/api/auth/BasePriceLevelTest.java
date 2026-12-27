package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A shop is created with exactly one base price level, in the same transaction. */
@QuarkusTest
class BasePriceLevelTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    List<Map<String, Object>> pulledThings(String token, UUID shopId) {
        return given().auth().oauth2(token).queryParam("shopId", shopId.toString()).get("/v1/sync/pull")
                .then().statusCode(200).extract().jsonPath().getList("things");
    }

    void assertOneBaseLevel(String token, UUID shopId) throws SQLException {
        List<Map<String, Object>> things = pulledThings(token, shopId);
        assertEquals(1, things.size(), things.toString());
        Map<String, Object> level = things.get(0);
        assertEquals("priceLevel", level.get("kind"));
        Map<?, ?> data = (Map<?, ?>) level.get("data");
        assertEquals(java.util.Set.of("name", "isBase", "sort", "archivedAt", "createdAt"), data.keySet());
        assertEquals(null, data.get("name"), "the app shows its own word");
        assertEquals(true, data.get("isBase"));
        assertEquals(0, data.get("sort"));
        assertEquals(null, data.get("archivedAt"));
        try (Connection c = database.getConnection()) {
            assertEquals(level.get("id"), Sql.one(c, "SELECT base_price_level_id(?)::text", rs -> rs.getString(1),
                    shopId));
        }
    }

    @Test
    void registerShopMakesTheBaseLevel() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        assertOneBaseLevel(o.access(), o.shopId);
    }

    @Test
    void anAddedShopHasItsOwnBaseLevel() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        UUID added = UUID.randomUUID();
        JsonPath reply = given().header("X-Forwarded-For", client.ip).auth().oauth2(o.access())
                .contentType(ContentType.JSON)
                .body(Map.of("shopId", added.toString(), "shopName", "Kejetia", "country", "GH"))
                .post("/v1/shops").then().statusCode(201).extract().jsonPath();
        assertOneBaseLevel(reply.getString("accessToken"), added);
        assertOneBaseLevel(o.access(), o.shopId);
    }

    @Test
    void aRefusedRegistrationLeavesNoSecondLevel() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        client.register(AuthClient.newPhone(), AuthClient.PIN, o.shopId, UUID.randomUUID()).statusCode(409);
        assertOneBaseLevel(o.access(), o.shopId);
    }

    @Test
    void aSalespersonPullsItToo() throws SQLException {
        StaffFixture s = StaffFixture.create(client);
        assertOneBaseLevel(s.access, s.owner.shopId);
    }
}
