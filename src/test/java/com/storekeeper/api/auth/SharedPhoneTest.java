package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.TestPlans;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Shared phone: the owner's endpoints (owner only, manage_staff), the seller list, seller PINs set
 * by the owner and changed on the phone, and {@code soldBy} on pushed records.
 */
@QuarkusTest
class SharedPhoneTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String PIN = "4821";
    static final String RESET_PIN = "7305";
    static final String PHONE_PIN = "1590";

    final AuthClient client = new AuthClient();

    /**
     * An owner, a salesperson signed in on the till phone ({@code staff}) and a second salesperson
     * of the same shop ({@code kofi}) who sells on it.
     */
    final class Shop {
        final StaffFixture staff = StaffFixture.create(client);
        final AuthClient.Owner owner = staff.owner;
        final UUID shopId = owner.shopId;
        final UUID phone = staff.deviceId;
        final String kofi;

        Shop() {
            kofi = given().auth().oauth2(owner.access()).contentType(ContentType.JSON)
                    .body(Map.of("name", "Abena", "phone", AuthClient.newPhone(), "tempPin", StaffFixture.TEMP_PIN))
                    .post("/v1/shops/" + shopId + "/staff").then().statusCode(201).extract().path("userId");
        }

        String base() {
            return "/v1/shops/" + shopId + "/devices/" + phone;
        }

        ValidatableResponse shared(String access, boolean on) {
            return given().auth().oauth2(access).contentType(ContentType.JSON).body(Map.of("shared", on))
                    .post(base() + "/shared").then();
        }

        ValidatableResponse add(String access, String userId) {
            return given().auth().oauth2(access).contentType(ContentType.JSON).body(Map.of("userId", userId))
                    .post(base() + "/sellers").then();
        }

        ValidatableResponse remove(String access, String userId) {
            return given().auth().oauth2(access).post(base() + "/sellers/" + userId + "/remove").then();
        }

        ValidatableResponse pin(String access, String userId, String pin) {
            return given().auth().oauth2(access).contentType(ContentType.JSON).body(Map.of("pin", pin))
                    .post(base() + "/sellers/" + userId + "/pin").then();
        }

        ValidatableResponse view(String access) {
            return given().auth().oauth2(access).get(base() + "/sellers").then();
        }

        /** What the till phone reads about itself. */
        JsonNode phoneView() {
            return json(given().auth().oauth2(staff.access).queryParam("shopId", shopId.toString())
                    .get("/v1/device/sellers").then().statusCode(200).extract().asString());
        }

        Response changeOnPhone(String userId, SellerPins.Hashed h, long updatedAt) {
            return given().header("X-Forwarded-For", client.ip).auth().oauth2(staff.access)
                    .contentType(ContentType.JSON)
                    .body(Map.of("shopId", shopId.toString(), "salt", h.salt(), "hash", h.hash(), "updatedAt", updatedAt))
                    .post("/v1/device/sellers/" + userId + "/pin");
        }

        /** Shared on, Kofi on the list with a PIN. */
        Shop ready() {
            shared(owner.access(), true).statusCode(204);
            add(owner.access(), kofi).statusCode(204);
            pin(owner.access(), kofi, PIN).statusCode(204);
            return this;
        }

        JsonNode push(String access, ObjectNode... events) {
            ObjectNode b = JSON.createObjectNode();
            b.put("deviceId", phone.toString());
            b.put("batchId", UUID.randomUUID().toString());
            b.put("shopId", shopId.toString());
            b.putArray("events").addAll(List.of(events));
            b.putArray("things");
            return json(given().auth().oauth2(access).contentType(ContentType.JSON).body(b.toString())
                    .post("/v1/sync/push").then().statusCode(200).extract().asString());
        }

        /** A sale as the till phone makes it: actor the signed-in salesperson, no cost on the lines. */
        ObjectNode sale(String soldBy) {
            return sale("sale", staff.userId, soldBy);
        }

        ObjectNode sale(String type, String actor, String soldBy) {
            ObjectNode e = event("transaction", actor, soldBy);
            ((ObjectNode) e.get("payload")).put("type", type).put("items_json",
                    "[{\"productId\":\"p1\",\"quantityMilli\":1000,\"unit\":\"piece\",\"unitPricePesewas\":3300,"
                            + "\"total_amount\":3300,\"cost_at_sale_pesewas\":null}]");
            return e;
        }

        ObjectNode event(String type, String actor, String soldBy) {
            ObjectNode e = load("contract/events/" + type + ".json");
            e.put("id", UUID.randomUUID().toString());
            e.put("shopId", shopId.toString());
            e.put("deviceId", phone.toString());
            e.put("actorId", actor);
            if (soldBy != null) {
                e.put("soldBy", soldBy);
            }
            return e;
        }

        /** The pulled event with this id, as the owner sees it. */
        JsonNode pulled(String id) {
            JsonNode res = json(given().auth().oauth2(owner.access()).queryParam("shopId", shopId.toString())
                    .queryParam("since", 0).get("/v1/sync/pull").then().statusCode(200).extract().asString());
            for (JsonNode e : res.get("events")) {
                if (e.get("id").asText().equals(id)) {
                    return e;
                }
            }
            throw new AssertionError("not pulled: " + id);
        }
    }

    // ---------------------------------------------------------------- owner endpoints

    @Test
    void ownerEndpointsAreOwnerOnly() {
        Shop s = new Shop();
        for (Function<String, ValidatableResponse> call : ownerCalls(s)) {
            call.apply(s.staff.access).statusCode(403).body("error", org.hamcrest.Matchers.equalTo("forbidden"));
        }
        // Another owner: the shop is not in their token.
        AuthClient.Owner other = client.newOwner();
        for (Function<String, ValidatableResponse> call : ownerCalls(s)) {
            call.apply(other.access()).statusCode(403);
        }
        for (Function<String, ValidatableResponse> call : ownerCalls(s)) {
            call.apply(s.owner.access()).statusCode(org.hamcrest.Matchers.lessThan(300));
        }
    }

    @Test
    void aPlanWithoutManageStaffRefusesWithNotInPlan() {
        Shop s = new Shop();
        TestPlans.give(PlansAuthTest.owner(s.owner), TestPlans.allBut(Capability.MANAGE_STAFF), "{}");
        for (Function<String, ValidatableResponse> call : ownerCalls(s)) {
            call.apply(s.owner.access()).statusCode(403).body("error", org.hamcrest.Matchers.equalTo("not_in_plan"));
        }
    }

    @Test
    void aPhoneWithNoSalespersonOfTheShopIsNotFound() {
        Shop s = new Shop();
        String base = "/v1/shops/" + s.shopId + "/devices/";
        for (UUID device : List.of(UUID.randomUUID(), s.owner.deviceId)) {
            given().auth().oauth2(s.owner.access()).get(base + device + "/sellers").then().statusCode(404)
                    .body("error", org.hamcrest.Matchers.equalTo("not_found"));
        }
        s.shared(s.owner.access(), true).statusCode(204);
        s.shared(s.owner.access(), false).statusCode(204);
        given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON).body("{}")
                .post(s.base() + "/shared").then().statusCode(400)
                .body("error", org.hamcrest.Matchers.equalTo("invalid_shared"));
    }

    @Test
    void sellersAreAddedAndRemoved() {
        Shop s = new Shop();
        assertEquals(0, s.view(s.owner.access()).statusCode(200).extract().jsonPath().getList("sellers").size());
        s.add(s.owner.access(), s.kofi).statusCode(204);
        s.add(s.owner.access(), s.kofi).statusCode(204); // twice changes nothing
        s.add(s.owner.access(), s.staff.userId).statusCode(204);
        JsonNode v = json(s.view(s.owner.access()).statusCode(200).extract().asString());
        assertFalse(v.get("shared").asBoolean());
        assertEquals(2, v.get("sellers").size());
        for (JsonNode seller : v.get("sellers")) {
            assertFalse(seller.get("pinSet").asBoolean());
            assertEquals(List.of("name", "pinSet", "userId"), names(seller), "no hash for the owner");
        }
        // Not a salesperson of this shop: the owner, a stranger, a salesperson of another shop.
        StaffFixture elsewhere = StaffFixture.create(client);
        for (String id : List.of((String) s.owner.session.get("userId"), UUID.randomUUID().toString(),
                elsewhere.userId)) {
            s.add(s.owner.access(), id).statusCode(404);
        }
        s.remove(s.owner.access(), s.kofi).statusCode(204);
        s.remove(s.owner.access(), s.kofi).statusCode(404);
        assertEquals(List.of(s.staff.userId), json(s.view(s.owner.access()).extract().asString())
                .get("sellers").findValuesAsText("userId"));
    }

    @Test
    void aSalespersonRemovedFromTheShopLeavesTheList() {
        Shop s = new Shop().ready();
        given().auth().oauth2(s.owner.access()).post("/v1/shops/" + s.shopId + "/staff/" + s.kofi + "/remove")
                .then().statusCode(204);
        assertEquals(0, json(s.view(s.owner.access()).extract().asString()).get("sellers").size());
        assertEquals(0, s.phoneView().get("sellers").size());
    }

    // ---------------------------------------------------------------- seller PINs

    @Test
    void theOwnerSetsAndResetsASellerPin() {
        Shop s = new Shop();
        s.shared(s.owner.access(), true).statusCode(204);
        s.add(s.owner.access(), s.kofi).statusCode(204);
        JsonNode before = s.phoneView();
        assertTrue(before.get("shared").asBoolean());
        JsonNode none = before.get("sellers").get(0);
        assertFalse(none.get("pinSet").asBoolean());
        assertTrue(none.get("salt").isNull() && none.get("hash").isNull());

        for (String bad : List.of("123", "12345", "12a4", "", "١٢٣٤")) {
            s.pin(s.owner.access(), s.kofi, bad).statusCode(400).body("error", org.hamcrest.Matchers.equalTo("invalid_pin"));
        }
        s.pin(s.owner.access(), UUID.randomUUID().toString(), PIN).statusCode(404);

        String setBody = s.pin(s.owner.access(), s.kofi, PIN).statusCode(204).extract().asString();
        JsonNode first = s.phoneView();
        JsonNode k = first.get("sellers").get(0);
        assertTrue(k.get("pinSet").asBoolean());
        assertEquals(1, k.get("pinVersion").asInt());
        assertEquals(SellerPins.ITERATIONS, k.get("iterations").asInt());
        assertTrue(SellerPins.matches(PIN, k.get("salt").asText(), k.get("hash").asText()));
        assertFalse(SellerPins.matches(RESET_PIN, k.get("salt").asText(), k.get("hash").asText()));
        JsonNode params = first.get("pinHashing");
        assertEquals("PBKDF2-HMAC-SHA256", params.get("algorithm").asText());
        assertEquals(20000, params.get("iterations").asInt());
        assertEquals(16, params.get("saltBytes").asInt());
        assertEquals(32, params.get("hashBytes").asInt());

        s.pin(s.owner.access(), s.kofi, RESET_PIN).statusCode(204);
        JsonNode k2 = s.phoneView().get("sellers").get(0);
        assertEquals(2, k2.get("pinVersion").asInt());
        assertNotEquals(k.get("hash").asText(), k2.get("hash").asText());
        assertNotEquals(k.get("salt").asText(), k2.get("salt").asText());
        assertTrue(SellerPins.matches(RESET_PIN, k2.get("salt").asText(), k2.get("hash").asText()));

        String ownerView = s.view(s.owner.access()).statusCode(200).extract().asString();
        for (String body : List.of(setBody, ownerView, first.toString(), k2.toString())) {
            assertFalse(body.contains("\"" + PIN + "\"") || body.contains("\"" + RESET_PIN + "\""),
                    "a plain PIN in a response: " + body);
        }
        assertFalse(ownerView.contains(k2.get("hash").asText()), "the owner view carries a hash");
    }

    /** The vectors in contract/shared-phone.json are what the server computes, so the PWA can test against them. */
    @Test
    void theContractVectorsAndParametersMatch() {
        JsonNode f = load("contract/shared-phone.json");
        assertEquals(SellerPins.ALGORITHM, f.at("/pinHashing/algorithm").asText());
        assertEquals(SellerPins.ITERATIONS, f.at("/pinHashing/iterations").asInt());
        assertEquals(SellerPins.SALT_BYTES, f.at("/pinHashing/saltBytes").asInt());
        assertEquals(SellerPins.HASH_BYTES, f.at("/pinHashing/hashBytes").asInt());
        assertEquals(2, f.get("vectors").size());
        for (JsonNode v : f.get("vectors")) {
            assertTrue(SellerPins.matches(v.get("pin").asText(), v.get("salt").asText(), v.get("hash").asText()),
                    v.toString());
        }
        JsonNode v = f.get("vectors").get(0);
        assertFalse(SellerPins.matches("4822", v.get("salt").asText(), v.get("hash").asText()));
        assertEquals("invalid_soldBy", f.at("/soldBy/reason").asText());
    }

    @Test
    void thePhoneChangesASellerPinLastWriteWins() {
        Shop s = new Shop().ready();
        JsonNode k = s.phoneView().get("sellers").get(0);
        long stored = k.get("updatedAt").asLong();
        SellerPins.Hashed mine = SellerPins.hash(PHONE_PIN);

        JsonNode ok = json(s.changeOnPhone(s.kofi, mine, stored + 1000).then().statusCode(200).extract().asString());
        assertTrue(ok.get("applied").asBoolean());
        assertEquals(2, ok.get("pinVersion").asInt());
        assertEquals(stored + 1000, ok.get("updatedAt").asLong());
        JsonNode k2 = s.phoneView().get("sellers").get(0);
        assertEquals(mine.hash(), k2.get("hash").asText());
        assertEquals(mine.salt(), k2.get("salt").asText());
        assertTrue(SellerPins.matches(PHONE_PIN, k2.get("salt").asText(), k2.get("hash").asText()));

        // An older or equal write is not kept.
        SellerPins.Hashed older = SellerPins.hash("2468");
        for (long at : List.of(stored + 500, stored + 1000)) {
            JsonNode no = json(s.changeOnPhone(s.kofi, older, at).then().statusCode(200).extract().asString());
            assertFalse(no.get("applied").asBoolean());
            assertEquals(2, no.get("pinVersion").asInt());
            assertEquals(stored + 1000, no.get("updatedAt").asLong());
        }
        assertEquals(mine.hash(), s.phoneView().get("sellers").get(0).get("hash").asText());

        // The owner's reset wins over the phone's earlier change.
        s.pin(s.owner.access(), s.kofi, RESET_PIN).statusCode(204);
        assertEquals(3, s.phoneView().get("sellers").get(0).get("pinVersion").asInt());
    }

    @Test
    void aPinChangeFromThePhoneIsChecked() {
        Shop s = new Shop().ready();
        long at = s.phoneView().get("sellers").get(0).get("updatedAt").asLong() + 1000;
        SellerPins.Hashed h = SellerPins.hash(PHONE_PIN);
        Map<String, SellerPins.Hashed> bad = Map.of(
                "invalid_salt", new SellerPins.Hashed("AQID", h.hash()),
                "invalid_hash", new SellerPins.Hashed(h.salt(), h.salt()));
        bad.forEach((code, b) -> s.changeOnPhone(s.kofi, b, at).then().statusCode(400)
                .body("error", org.hamcrest.Matchers.equalTo(code)));
        for (long when : List.of(1_000_000L, System.currentTimeMillis() + 3 * 86_400_000L)) {
            s.changeOnPhone(s.kofi, h, when).then().statusCode(400)
                    .body("error", org.hamcrest.Matchers.equalTo("invalid_updatedAt"));
        }
        // Not on the list, and on the list without a first PIN.
        s.changeOnPhone(UUID.randomUUID().toString(), h, at).then().statusCode(404);
        s.add(s.owner.access(), s.staff.userId).statusCode(204);
        s.changeOnPhone(s.staff.userId, h, at).then().statusCode(409)
                .body("error", org.hamcrest.Matchers.equalTo("seller_pin_not_set"));
        // Shared off: the phone stops asking, sends no sellers and cannot change a PIN; the list stays.
        s.shared(s.owner.access(), false).statusCode(204);
        JsonNode off = s.phoneView();
        assertFalse(off.get("shared").asBoolean());
        assertEquals(0, off.get("sellers").size());
        s.changeOnPhone(s.kofi, h, at).then().statusCode(403).body("error", org.hamcrest.Matchers.equalTo("not_shared"));
        assertEquals(2, json(s.view(s.owner.access()).extract().asString()).get("sellers").size());
        // A shop not in the token.
        given().auth().oauth2(s.staff.access).queryParam("shopId", UUID.randomUUID().toString())
                .get("/v1/device/sellers").then().statusCode(403);
    }

    // ---------------------------------------------------------------- soldBy

    @Test
    void soldByAListedSellerIsAcceptedAndPulled() {
        Shop s = new Shop().ready();
        ObjectNode sale = s.sale(s.kofi);
        ObjectNode payment = s.event("payment", s.staff.userId, s.kofi);
        ObjectNode addon = s.sale("installment_addon", s.staff.userId, s.kofi);
        ObjectNode income = s.sale("income", s.staff.userId, s.kofi);
        JsonNode res = s.push(s.staff.access, sale, payment, addon, income);
        assertEquals(4, res.get("acceptedIds").size(), res.toString());
        JsonNode got = s.pulled(sale.get("id").asText());
        assertEquals(s.kofi, got.get("soldBy").asText());
        assertEquals(s.staff.userId, got.get("actorId").asText());
        assertEquals(s.kofi, s.pulled(payment.get("id").asText()).get("soldBy").asText());
    }

    @Test
    void soldByAStrangerIsRejected() {
        Shop s = new Shop().ready();
        StaffFixture elsewhere = StaffFixture.create(client);
        for (String stranger : List.of(UUID.randomUUID().toString(), elsewhere.userId, s.staff.userId)) {
            assertEquals(List.of("invalid_soldBy"), reasons(s.push(s.staff.access, s.sale(stranger))), stranger);
        }
    }

    @Test
    void soldByARemovedSellerIsRejectedButARepeatIsKept() {
        Shop s = new Shop().ready();
        ObjectNode before = s.sale(s.kofi);
        assertEquals(List.of(), reasons(s.push(s.staff.access, before)));
        s.remove(s.owner.access(), s.kofi).statusCode(204);
        assertEquals(List.of("invalid_soldBy"), reasons(s.push(s.staff.access, s.sale(s.kofi))));
        // The phone did not get the answer and sends the accepted sale again.
        JsonNode again = s.push(s.staff.access, before);
        assertEquals(1, again.get("acceptedIds").size(), again.toString());
        assertEquals(before.get("id").asText(), again.get("acceptedIds").get(0).asText());
    }

    @Test
    void onAPhoneThatIsNotSharedSoldByMustBeTheActor() {
        Shop s = new Shop();
        s.add(s.owner.access(), s.kofi).statusCode(204); // listed, but the phone is not shared
        assertEquals(List.of(), reasons(s.push(s.staff.access, s.sale(s.staff.userId))));
        assertEquals(List.of("invalid_soldBy"), reasons(s.push(s.staff.access, s.sale(s.kofi))));
        s.ready();
        s.shared(s.owner.access(), false).statusCode(204);
        assertEquals(List.of("invalid_soldBy"), reasons(s.push(s.staff.access, s.sale(s.kofi))));
    }

    @Test
    void theOtherRulesAreUnchanged() {
        Shop s = new Shop().ready();
        String ownerId = (String) s.owner.session.get("userId");
        // invalid_actor first, whatever soldBy says.
        assertEquals(List.of("invalid_actor"),
                reasons(s.push(s.staff.access, s.sale("sale", UUID.randomUUID().toString(), s.kofi))));
        // A salesperson still cannot push an owner-only kind, soldBy or not.
        assertEquals(List.of("owner_only"),
                reasons(s.push(s.staff.access, s.sale("expense", s.staff.userId, null))));
        // soldBy only on sale-type records.
        assertEquals(List.of("invalid"), reasons(s.push(s.staff.access, s.event("reminder", s.staff.userId, s.kofi))));
        assertEquals(List.of("invalid"), reasons(s.push(s.owner.access(), s.sale("expense", ownerId, ownerId))));
        assertEquals(List.of("invalid"), reasons(s.push(s.staff.access, s.sale("not-a-uuid"))));
        // An old request without soldBy: accepted, pulled with soldBy null.
        ObjectNode old = s.sale(null);
        assertEquals(List.of(), reasons(s.push(s.staff.access, old)));
        assertTrue(s.pulled(old.get("id").asText()).get("soldBy").isNull());
        ObjectNode nul = s.sale(null);
        nul.putNull("soldBy");
        assertEquals(List.of(), reasons(s.push(s.staff.access, nul)));
    }

    // ---------------------------------------------------------------- devices list

    @Test
    void theDevicesListShowsSharedAndTheSellerCount() {
        Shop s = new Shop();
        JsonNode d = device(s);
        assertFalse(d.get("shared").asBoolean());
        assertEquals(0, d.get("sellerCount").asInt());
        s.ready();
        s.add(s.owner.access(), s.staff.userId).statusCode(204);
        d = device(s);
        assertTrue(d.get("shared").asBoolean());
        assertEquals(2, d.get("sellerCount").asInt());
        s.shared(s.owner.access(), false).statusCode(204);
        d = device(s);
        assertFalse(d.get("shared").asBoolean());
        assertEquals(2, d.get("sellerCount").asInt());
    }

    // ---------------------------------------------------------------- helpers

    private static JsonNode device(Shop s) {
        JsonNode list = json(given().auth().oauth2(s.owner.access()).get("/v1/devices").then().statusCode(200)
                .extract().asString());
        for (JsonNode d : list) {
            if (d.get("id").asText().equals(s.phone.toString())) {
                return d;
            }
        }
        throw new AssertionError("phone not listed");
    }

    /** Every owner endpoint of the shared phone, each a valid call for the owner. */
    private static List<Function<String, ValidatableResponse>> ownerCalls(Shop s) {
        return List.of(
                s::view,
                a -> s.shared(a, true),
                a -> s.add(a, s.kofi),
                a -> s.pin(a, s.kofi, PIN),
                a -> s.remove(a, s.kofi));
    }

    static List<String> reasons(JsonNode res) {
        return res.get("rejected").findValuesAsText("reason");
    }

    static List<String> names(JsonNode n) {
        List<String> out = new java.util.ArrayList<>();
        n.fieldNames().forEachRemaining(out::add);
        out.sort(null);
        return out;
    }

    static JsonNode json(String s) {
        try {
            return JSON.readTree(s);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static ObjectNode load(String path) {
        try (InputStream in = SharedPhoneTest.class.getClassLoader().getResourceAsStream(path)) {
            return (ObjectNode) JSON.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
