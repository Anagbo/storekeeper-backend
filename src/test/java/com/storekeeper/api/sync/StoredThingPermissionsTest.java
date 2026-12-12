package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@QuarkusTest
class StoredThingPermissionsTest {

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID staff = UUID.randomUUID();
    final String owner = TestTokens.owner(shop);
    final String salesperson = TestTokens.token(staff, Role.SALESPERSON, shop);

    @ParameterizedTest
    @ValueSource(strings = {"customer", "debt"})
    void onlyTheOwnerCanReviveATombstone(String kind) {
        ObjectNode tombstone = Fixtures.record("things/" + kind + ".json", shop);
        long deletedAt = tombstone.get("at").asLong();
        ((ObjectNode) tombstone.get("changes")).put("deletedAt", deletedAt);
        assertAccepted(pushThings(owner, tombstone), id(tombstone));

        ObjectNode revival = tombstone.deepCopy().put("at", deletedAt - 1);
        revival.putObject("changes").putNull("deletedAt");
        assertOwnerOnly(pushThings(salesperson, revival), id(tombstone));
        revival.put("at", deletedAt + 1);
        assertOwnerOnly(pushThings(salesperson, revival), id(tombstone));
        assertEquals(deletedAt, pull().getLong("things[0].deletedAt"));

        assertAccepted(pushThings(owner, revival), id(tombstone));
        assertNull(pull().get("things[0].deletedAt"));
    }

    @Test
    void onlyTheOwnerCanChangeTheStoredDebtsCustomerLink() {
        ObjectNode first = Fixtures.record("things/customer.json", shop);
        ObjectNode second = Fixtures.record("things/customer.json", shop);
        ObjectNode debt = Fixtures.record("things/debt.json", shop);
        ((ObjectNode) debt.get("changes")).put("customerId", id(first));
        assertAccepted(pushThings(owner, first, second, debt), id(first), id(second), id(debt));

        ObjectNode edit = debt.deepCopy().put("at", debt.get("at").asLong() + 1);
        ObjectNode changes = edit.putObject("changes").put("customerId", id(first)).put("frequency", "monthly");
        assertAccepted(pushThings(salesperson, edit), id(debt));
        edit.put("at", edit.get("at").asLong() + 1);
        changes.put("customerId", id(second));
        assertOwnerOnly(pushThings(salesperson, edit), id(debt));
        changes.putNull("customerId");
        assertOwnerOnly(pushThings(salesperson, edit), id(debt));
        assertEquals(id(first), pull().getString("things[2].data.customerId"));

        changes.put("customerId", id(second));
        assertAccepted(pushThings(owner, edit), id(debt));
        assertEquals(id(second), pull().getString("things[2].data.customerId"));
    }

    @Test
    void salespersonCanCreateTheirOwnCreditSaleAndItsDebt() {
        ObjectNode customer = Fixtures.record("things/customer.json", shop);
        ObjectNode debt = Fixtures.record("things/debt.json", shop);
        ObjectNode sale = Fixtures.record("events/transaction.json", shop).put("actorId", staff.toString());
        ((ObjectNode) sale.get("payload")).put("payment_method", "credit").put("cashReceivedPesewas", 0)
                .put("signedAmountPesewas", 3300).put("customerId", id(customer)).put("debtId", id(debt))
                .put("items_json", "[]");
        ((ObjectNode) debt.get("changes")).put("customerId", id(customer));
        assertAccepted(push(salesperson, List.of(sale), List.of(customer, debt)), id(sale), id(customer), id(debt));
        assertEquals(id(customer), pull().getString("things[1].data.customerId"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void salespersonCanEditALiveCustomerWithOrWithoutAnExplicitNull(boolean includeDeletedAt) {
        ObjectNode customer = Fixtures.record("things/customer.json", shop);
        ((ObjectNode) customer.get("changes")).remove("deletedAt");
        assertAccepted(pushThings(owner, customer), id(customer));

        ObjectNode edit = customer.deepCopy().put("at", customer.get("at").asLong() + 1);
        ObjectNode changes = edit.putObject("changes").put("name", "New name");
        if (includeDeletedAt) {
            changes.putNull("deletedAt");
        }
        assertAccepted(pushThings(salesperson, edit), id(customer));
        assertEquals("New name", pull().getString("things[0].data.name"));
    }

    private JsonPath pushThings(String token, ObjectNode... things) {
        return push(token, List.of(), List.of(things));
    }

    private JsonPath push(String token, List<ObjectNode> events, List<ObjectNode> things) {
        return given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(Fixtures.batch(shop, device, events, things).toString())
                .post("/v1/sync/push").then().statusCode(200).extract().jsonPath();
    }

    private JsonPath pull() {
        return given().auth().oauth2(owner).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().jsonPath();
    }

    private static String id(ObjectNode record) {
        return record.get("id").asText();
    }

    private static void assertAccepted(JsonPath response, String... ids) {
        assertEquals(List.of(ids), response.getList("acceptedIds"));
        assertEquals(List.of(), response.getList("rejected"));
    }

    private static void assertOwnerOnly(JsonPath response, String id) {
        assertEquals(List.of(), response.getList("acceptedIds"));
        assertEquals(List.of(id), response.getList("rejected.id"));
        assertEquals(List.of("owner_only"), response.getList("rejected.reason"));
    }
}
