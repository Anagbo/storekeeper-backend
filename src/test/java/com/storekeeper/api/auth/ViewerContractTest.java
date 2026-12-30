package com.storekeeper.api.auth;

import static com.storekeeper.api.auth.AuthContractTest.JSON;
import static com.storekeeper.api.auth.AuthContractTest.check;
import static com.storekeeper.api.auth.AuthContractTest.load;
import static com.storekeeper.api.auth.AuthContractTest.request;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The fixtures of the calls about a viewer, checked as {@link AuthContractTest} checks the others. A
 * class of its own, so the two can run at the same time.
 */
@QuarkusTest
class ViewerContractTest {

    final AuthClient client = new AuthClient();
    /** Only for its {@code call}. */
    final AuthContractTest contract = new AuthContractTest();

    @Test
    void add() {
        ObjectNode f = load("viewer-add.json");
        ObjectNode req = request(f, AuthApi.NewViewer.class).put("phone", AuthClient.newPhone());
        check(f, contract.call(f, client.newOwner().access(), req, Map.of()));
    }

    @Test
    void list() {
        ViewerFixture v = ViewerFixture.create(client);
        ObjectNode f = load("viewers.json");
        check(f, contract.call(f, v.ownerAccess, null, Map.of()));
        // The second one never signed in: the same fields, lastSeenAt null.
        String yaw = ViewersTest.add(v.ownerAccess, "Yaw", AuthClient.newPhone(), false).statusCode(201)
                .extract().path("userId");
        for (JsonNode item : JSON.valueToTree(contract.call(f, v.ownerAccess, null, Map.of()).jsonPath().getList(""))) {
            if (item.get("id").asText().equals(yaw)) {
                AuthContractTest.sameShape(f.at("/response/1"), item, "a viewer who never signed in");
            }
        }
    }

    @Test
    void switchResetAndRemove() {
        ViewerFixture v = ViewerFixture.create(client);
        Map<String, String> id = Map.of("viewerId", v.userId.toString());
        ObjectNode f = load("viewer-sees-profit.json");
        check(f, contract.call(f, v.ownerAccess, request(f, AuthApi.SeesProfit.class), id));
        f = load("viewer-reset-pin.json");
        check(f, contract.call(f, v.ownerAccess, request(f, AuthApi.ResetPin.class), id));
        f = load("viewer-remove.json");
        check(f, contract.call(f, v.ownerAccess, null, id));
    }

    @Test
    void events() {
        ViewerFixture v = ViewerFixture.create(client);
        ViewersTest.setSeesProfit(v.ownerAccess, v.userId.toString(), false).statusCode(204);
        ObjectNode f = load("viewer-events.json");
        check(f, contract.call(f, v.access(), null, Map.of()));
        check(f, contract.call(f, v.ownerAccess, null, Map.of()));
    }

    /** The same five changes as in the fixture, in its order, so each kind has its own nulls and no others. */
    @Test
    void changes() {
        ViewerFixture v = ViewerFixture.create(client);
        String item = UUID.randomUUID().toString();
        String level = UUID.randomUUID().toString();
        String price = UUID.randomUUID().toString();
        String customer = UUID.randomUUID().toString();
        push(v, change("priceLevel", level, 0, Map.of("name", "Wholesale")),
                change("product", item, 0, Map.of("name", "Milo 400g", "defaultPricePesewas", 1200)),
                change("itemPrice", price, 0, Map.of("productId", item, "priceLevelId", level, "pricePesewas", 1100)),
                change("customer", customer, 0, Map.of("name", "Kojo Asante", "phone", "0241234567")));
        push(v, change("product", item, 1, Map.of("defaultPricePesewas", 1300, "cost_price_pesewas", 900)));
        push(v, change("itemPrice", price, 2, Map.of("pricePesewas", 1000)));
        push(v, change("customer", customer, 3, Map.of("deletedAt", CHANGED_AT)));
        push(v, change("customer", customer, 4, Collections.singletonMap("deletedAt", null)));

        ObjectNode f = load("changes.json");
        for (String token : List.of(v.access(), v.ownerAccess)) {
            Response res = contract.call(f, token, null, Map.of("shopId", v.owner.shopId.toString(), "after", "0"));
            assertEquals(200, res.statusCode(), res.asString());
            JsonNode page = JSON.valueToTree(res.jsonPath().getMap(""));
            assertEquals(AuthContractTest.names(f.get("response")), AuthContractTest.names(page));
            JsonNode expected = f.at("/response/changes");
            JsonNode actual = page.get("changes");
            assertEquals(expected.size(), actual.size(), actual.toString());
            for (int i = 0; i < expected.size(); i++) {
                AuthContractTest.sameShape(expected.get(i), actual.get(i), "change " + i);
                for (String same : List.of("kind", "thing", "name", "levelName", "old", "new")) {
                    assertEquals(expected.get(i).get(same), actual.get(i).get(same), same + " of change " + i);
                }
            }
        }
    }

    private static final long CHANGED_AT = 1796022000000L;

    private static Map<String, Object> change(String kind, String id, int later, Map<String, ?> changes) {
        return Map.of("kind", kind, "id", id, "at", CHANGED_AT + later, "changes", changes);
    }

    @SafeVarargs
    private static void push(ViewerFixture v, Map<String, Object>... things) {
        String shop = v.owner.shopId.toString();
        String device = v.owner.deviceId.toString();
        List<Map<String, Object>> sent = Arrays.stream(things).map(t -> {
            Map<String, Object> all = new HashMap<>(t);
            all.put("shopId", shop);
            all.put("deviceId", device);
            return all;
        }).toList();
        JsonNode body = JSON.valueToTree(Map.of("deviceId", device, "batchId", UUID.randomUUID().toString(),
                "shopId", shop, "events", List.of(), "things", sent));
        ViewersTest.owner(v.ownerAccess).body(body.toString()).post("/v1/sync/push").then().statusCode(200)
                .body("rejected.size()", equalTo(0));
    }

    /** The first sign-in and then a recovery with the code it gave. */
    @Test
    void changePinAndRecover() {
        AuthClient.Owner owner = client.newOwner();
        String phone = AuthClient.newPhone();
        ViewersTest.add(owner.access(), "Efua", phone, true).statusCode(201);
        String device = UUID.randomUUID().toString();
        ObjectNode f = load("change-pin-viewer.json");
        Response changed = contract.call(f, null, request(f, AuthApi.ChangePin.class).put("phone", phone)
                .put("pin", StaffFixture.TEMP_PIN).put("deviceId", device), Map.of());
        check(f, changed);
        assertEquals(rights(f), JSON.valueToTree(changed.path("capabilities")), "the rights are the contract itself");
        f = load("recover-viewer-pin.json");
        Response recovered = contract.call(f, null, request(f, AuthApi.RecoverOwnerPin.class).put("phone", phone)
                .put("recoveryCode", changed.<String>path("recoveryCode")).put("deviceId", device), Map.of());
        check(f, recovered);
        assertEquals("viewer", recovered.path("role"));
    }

    @Test
    void refreshWithTheSwitchOff() {
        ViewerFixture v = ViewerFixture.create(client);
        ViewersTest.setSeesProfit(v.ownerAccess, v.userId.toString(), false).statusCode(204);
        ObjectNode f = load("refresh-viewer-no-profit.json");
        Response res = contract.call(f, null, request(f, AuthApi.RefreshRequest.class).put("refreshToken", v.refresh())
                .put("deviceId", v.deviceId.toString()), Map.of());
        check(f, res);
        assertEquals(rights(f), JSON.valueToTree(res.path("capabilities")), "the rights are the contract itself");
        assertTrue(!rights(f).toString().contains("view_profit"));
    }

    @Test
    void removedAndBlockedSayWhoAndWhen() {
        ViewerFixture v = ViewerFixture.create(client);
        ViewersTest.owner(v.ownerAccess).post("/v1/devices/" + v.deviceId + "/revoke").then().statusCode(200);
        ObjectNode f = load("errors/device_revoked_viewer.json");
        check(f, contract.call(f, null, request(f, AuthApi.Login.class).put("phone", v.phone)
                .put("pin", ViewerFixture.PIN).put("deviceId", v.deviceId.toString()), Map.of()));
        ViewerRemovalTest.remove(v).statusCode(204);
        f = load("errors/removed_from_shop_viewer.json");
        for (UUID shop : List.of(v.owner.shopId, v.shop2)) {
            check(f, contract.call(f, v.access(), null, Map.of("shopId", shop.toString())));
        }
    }

    private static JsonNode rights(ObjectNode fixture) {
        return fixture.at("/response/capabilities");
    }
}
