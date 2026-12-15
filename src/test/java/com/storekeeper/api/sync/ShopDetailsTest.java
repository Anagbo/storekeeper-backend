package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * rules_global.receipt_identity: the shop's optional {@code address} (80) and {@code phone} (20),
 * on the shop thing, written by the owner only and pulled by every role.
 */
@QuarkusTest
class ShopDetailsTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final String owner = TestTokens.owner(shop);
    final String salesperson = TestTokens.salesperson(shop);
    long at = 1796022000000L;

    ObjectNode shopChange(ObjectNode changes) {
        ObjectNode t = Fixtures.record("things/shop.json", shop);
        t.put("id", shop.toString());
        t.put("deviceId", device.toString());
        t.put("at", at += 1000);
        t.set("changes", changes);
        return t;
    }

    ObjectNode changes() {
        return Fixtures.JSON.createObjectNode().put("name", "Ama's Provisions");
    }

    List<String> push(String token, ObjectNode thing) {
        JsonNode result = SalespersonPullTest.push(token, Fixtures.batch(shop, device, List.of(), List.of(thing)));
        List<String> reasons = new ArrayList<>();
        result.get("rejected").forEach(r -> reasons.add(r.get("reason").asText()));
        return reasons;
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
    void theOwnerSavesThemTrimmedAndEveryRolePullsThem() {
        assertEquals(List.of(), push(owner, shopChange(changes()
                .put("address", "  Shop 12, Kejetia Market, Kumasi \n").put("phone", " 024 412 3456 "))));
        for (String token : List.of(owner, salesperson)) {
            JsonNode data = pulledShop(token);
            assertEquals("Shop 12, Kejetia Market, Kumasi", data.get("address").textValue());
            assertEquals("024 412 3456", data.get("phone").textValue(), "kept as typed, no country rule");
        }
    }

    @Test
    void emptyOrBlankBecomesNull() {
        assertEquals(List.of(), push(owner, shopChange(changes().put("address", "Kejetia").put("phone", "0244"))));
        assertEquals(List.of(), push(owner, shopChange(changes().put("address", "").put("phone", "   "))));
        JsonNode data = pulledShop(owner);
        assertTrue(data.get("address").isNull(), data.toString());
        assertTrue(data.get("phone").isNull(), data.toString());
    }

    @Test
    void exactlyTheLimitIsAcceptedAndOneMoreIsRefused() {
        String address = "a".repeat(80);
        String phone = "0".repeat(20);
        assertEquals(List.of(), push(owner, shopChange(changes().put("address", " " + address + " ").put("phone", phone))));
        assertEquals(List.of("invalid"), push(owner, shopChange(changes().put("address", address + "b"))));
        assertEquals(List.of("invalid"), push(owner, shopChange(changes().put("phone", phone + "1"))));
        JsonNode data = pulledShop(owner);
        assertEquals(address, data.get("address").textValue(), "a refused change stores nothing");
        assertEquals(phone, data.get("phone").textValue());
    }

    @Test
    void charactersAreCountedNotUtf16Units() {
        String address = "🏪".repeat(80); // 80 characters, 160 UTF-16 units
        assertEquals(List.of(), push(owner, shopChange(changes().put("address", address))));
        assertEquals(address, pulledShop(owner).get("address").textValue());
    }

    @Test
    void onlyTextOrNullIsAccepted() {
        ObjectNode number = changes().put("phone", 244123456);
        assertEquals(List.of("invalid"), push(owner, shopChange(number)));
        ObjectNode object = changes();
        object.putObject("address").put("street", "Kejetia");
        assertEquals(List.of("invalid"), push(owner, shopChange(object)));
        assertEquals(List.of(), push(owner, shopChange(changes().putNull("address").putNull("phone"))));
    }

    @Test
    void aSalespersonCannotWriteThem() {
        assertEquals(List.of("owner_only"), push(salesperson, shopChange(
                Fixtures.JSON.createObjectNode().put("address", "Kejetia"))));
        assertEquals(List.of("owner_only"), push(salesperson, shopChange(
                Fixtures.JSON.createObjectNode().put("phone", "0244"))));
    }

    @Test
    void aShopWithoutThemPullsNull() {
        assertEquals(List.of(), push(owner, shopChange(changes())));
        for (String token : List.of(owner, salesperson)) {
            JsonNode data = pulledShop(token);
            assertTrue(data.path("address").isMissingNode() || data.get("address").isNull(), data.toString());
            assertTrue(data.path("phone").isMissingNode() || data.get("phone").isNull(), data.toString());
        }
    }
}
