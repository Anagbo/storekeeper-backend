package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The shop's optional {@code appPalette} and {@code exportLook}, on the shop thing: a short text
 * each, written by the owner only and pulled by every role. A plan never refuses them.
 */
@QuarkusTest
class ShopLooksTest {

    static final List<String> FIELDS = List.of("appPalette", "exportLook");

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID ownerId = UUID.randomUUID(); // its own owner: a test changes the plan
    final String owner = TestTokens.token(ownerId, Role.OWNER, shop);
    final String salesperson = TestTokens.salesperson(shop);
    long at = 1796022000000L;

    ObjectNode changes() {
        return Fixtures.JSON.createObjectNode();
    }

    /** The reasons of the refused records of a push of one shop change; empty when it was accepted. */
    List<String> push(String token, ObjectNode changes) {
        ObjectNode t = Fixtures.record("things/shop.json", shop);
        t.put("id", shop.toString());
        t.put("deviceId", device.toString());
        t.put("at", at += 1000);
        t.set("changes", changes);
        return SalespersonPullTest.push(token, Fixtures.batch(shop, device, List.of(), List.of(t)))
                .get("rejected").findValuesAsText("reason");
    }

    JsonNode pulledShop(String token) {
        JsonNode page = SalespersonPullTest.json(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", 0).queryParam("limit", 500).get("/v1/sync/pull")
                .then().statusCode(200).extract().asString());
        for (JsonNode t : page.get("things")) {
            if (t.get("id").asText().equals(shop.toString())) {
                return t.get("data");
            }
        }
        throw new AssertionError("no shop thing pulled");
    }

    @Test
    void theOwnerSavesThemAndEveryRolePullsThem() {
        assertEquals(List.of(), push(owner, changes().put("appPalette", "mint").put("exportLook", "plain")));
        for (String token : List.of(owner, salesperson)) {
            JsonNode data = pulledShop(token);
            assertEquals("mint", data.get("appPalette").textValue());
            assertEquals("plain", data.get("exportLook").textValue());
        }
    }

    @Test
    void nullClearsThem() {
        assertEquals(List.of(), push(owner, changes().put("appPalette", "mint").put("exportLook", "plain")));
        assertEquals(List.of(), push(owner, changes().putNull("appPalette").putNull("exportLook")));
        JsonNode data = pulledShop(salesperson);
        for (String field : FIELDS) {
            assertTrue(data.get(field).isNull(), data.toString());
        }
    }

    @Test
    void oneTo32CharactersAreAcceptedAndNoneOr33Refused() {
        for (String field : FIELDS) {
            assertEquals(List.of(), push(owner, changes().put(field, "m")), field);
            assertEquals(List.of(), push(owner, changes().put(field, "a".repeat(32))), field);
            assertEquals(List.of("invalid"), push(owner, changes().put(field, "a".repeat(33))), field);
            assertEquals(List.of("invalid"), push(owner, changes().put(field, "")), field);
            assertEquals("a".repeat(32), pulledShop(owner).get(field).textValue(), "a refused change stores nothing");
        }
    }

    @Test
    void anythingButTextAndAnyControlCharacterAreRefused() {
        for (String field : FIELDS) {
            assertEquals(List.of("invalid"), push(owner, changes().put(field, 7)), field);
            assertEquals(List.of("invalid"), push(owner, changes().put(field, true)), field);
            ObjectNode object = changes();
            object.putObject(field).put("key", "mint");
            assertEquals(List.of("invalid"), push(owner, object), field);
            for (String control : List.of("\n", "\t", "\u0000", "\u001f", "\u007f", "\u0085")) {
                assertEquals(List.of("invalid"), push(owner, changes().put(field, "mi" + control + "nt")),
                        field + " U+" + Integer.toHexString(control.charAt(0)));
            }
        }
    }

    @Test
    void aSalespersonCannotWriteThem() {
        for (String field : FIELDS) {
            assertEquals(List.of("owner_only"), push(salesperson, changes().put(field, "mint")), field);
        }
    }

    /** No refusal for the look: it would refuse the shop name sent with it, and a retry would never pass. */
    @Test
    void aPlanWithoutTheCapabilitiesDoesNotRefuseThem() {
        TestPlans.put(ownerId, "free");
        assertEquals(List.of(), push(owner, changes().put("name", "Ama's New Name").put("appPalette", "mint")
                .put("exportLook", "plain")));
        JsonNode data = pulledShop(owner);
        assertEquals("Ama's New Name", data.get("name").textValue());
        assertEquals("mint", data.get("appPalette").textValue());
        assertEquals("plain", data.get("exportLook").textValue());
        // The shop record itself still needs change_shop_settings, look or not.
        TestPlans.give(ownerId, TestPlans.allBut(Capability.CHANGE_SHOP_SETTINGS), "{}");
        assertEquals(List.of("not_in_plan"), push(owner, changes().put("appPalette", "sand")));
    }
}
