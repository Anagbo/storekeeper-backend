package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * contract/README.md "Invoice number": a credit sale's optional {@code invoice_no} has the rule of
 * {@code receipt_no} (letters, digits and dashes, 1 to 24 characters) and is stored and returned
 * unchanged to every role.
 */
@QuarkusTest
class InvoiceNumberTest {

    static final String CREDIT_SALE = "events/transaction-credit-sale.json";

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final UUID seller = UUID.randomUUID();
    final String ownerToken = TestTokens.token(owner, Role.OWNER, shop);
    final String sellerToken = TestTokens.token(seller, Role.SALESPERSON, shop);

    /** The contract's credit sale, made by {@code actor}; without item lines, which carry an owner-only cost. */
    ObjectNode creditSale(UUID actor, JsonNode invoiceNo) {
        ObjectNode e = Fixtures.record(CREDIT_SALE, shop);
        e.put("deviceId", device.toString()).put("actorId", actor.toString());
        ObjectNode p = payload(e).put("items_json", "[]");
        if (invoiceNo == null) {
            p.remove(PushRecords.INVOICE_NO);
        } else {
            p.set(PushRecords.INVOICE_NO, invoiceNo);
        }
        return e;
    }

    static JsonNode text(String s) {
        return Fixtures.JSON.getNodeFactory().textNode(s);
    }

    static ObjectNode payload(ObjectNode event) {
        return (ObjectNode) event.get("payload");
    }

    List<String> push(String token, ObjectNode... events) {
        return SalespersonCostStampTest.reasons(
                SalespersonPullTest.push(token, Fixtures.batch(shop, device, List.of(events), List.of())));
    }

    /** The pulled payload of {@code event}, or null when the server does not have it. */
    JsonNode pulled(String token, ObjectNode event) {
        JsonNode page = SalespersonPullTest.json(given().auth().oauth2(token).queryParam("shopId", shop.toString())
                .queryParam("since", 0).queryParam("limit", 500).get("/v1/sync/pull")
                .then().statusCode(200).extract().asString());
        for (JsonNode e : page.get("events")) {
            if (e.get("id").asText().equals(event.get("id").asText())) {
                return e.get("payload");
            }
        }
        return null;
    }

    @Test
    void theContractCreditSaleWithBothNumbersComesBackUnchanged() {
        ObjectNode sale = Fixtures.record(CREDIT_SALE, shop);
        sale.put("deviceId", device.toString()).put("actorId", owner.toString());
        assertEquals("7QX2-A-0002", payload(sale).get("receipt_no").textValue());
        assertEquals("INV-7QX2-A-0001", payload(sale).get("invoice_no").textValue());
        assertEquals(List.of(), push(ownerToken, sale));
        assertEquals(payload(sale), pulled(ownerToken, sale));
    }

    @Test
    void aSalespersonsCreditSaleKeepsItsNumberForBothRoles() {
        ObjectNode sale = creditSale(seller, text("INV-7QX2-AB-10000"));
        assertEquals(List.of(), push(sellerToken, sale));
        for (String token : List.of(ownerToken, sellerToken)) {
            assertEquals("INV-7QX2-AB-10000", pulled(token, sale).get("invoice_no").textValue());
        }
    }

    @Test
    void anOldPayloadWithoutItAndANullStillWork() {
        ObjectNode old = creditSale(owner, null);
        ObjectNode nulled = creditSale(owner, Fixtures.JSON.nullNode());
        assertEquals(List.of(), push(ownerToken, old, nulled));
        assertFalse(pulled(ownerToken, old).has("invoice_no"));
        assertTrue(pulled(ownerToken, nulled).get("invoice_no").isNull());
    }

    @Test
    void oneTo24CharactersAreAcceptedAnd25Refused() {
        assertEquals(List.of(), push(ownerToken, creditSale(owner, text("A")), creditSale(owner, text("A".repeat(24)))));
        assertEquals(List.of("invalid"), push(ownerToken, creditSale(owner, text("A".repeat(25)))));
    }

    @Test
    void badCharactersAndWrongTypesAreRefusedAndTheRestIsStored() {
        List<JsonNode> bad = new ArrayList<>();
        for (String s : List.of("", "INV 7QX2 A 0001", "INV_7QX2_A_0001", "INV/7QX2/A/0001", "INV-7QX2-Á-0001",
                "INV-7QX2-A-0001\n")) {
            bad.add(text(s));
        }
        bad.add(Fixtures.JSON.getNodeFactory().numberNode(1));
        bad.add(Fixtures.JSON.createObjectNode().put("code", "7QX2"));
        bad.add(Fixtures.JSON.createArrayNode().add("7QX2"));
        for (JsonNode value : bad) {
            ObjectNode refused = creditSale(owner, value);
            ObjectNode good = creditSale(owner, text("INV-7QX2-A-0002"));
            assertEquals(List.of("invalid"), push(ownerToken, refused, good), value.toString());
            assertEquals(null, pulled(ownerToken, refused), value.toString());
            assertEquals("INV-7QX2-A-0002", pulled(ownerToken, good).get("invoice_no").textValue());
        }
    }

    @Test
    void aNumberCannotBeAddedToOrChangedOnAStoredSale() {
        ObjectNode sale = creditSale(owner, null);
        assertEquals(List.of(), push(ownerToken, sale));
        ObjectNode added = sale.deepCopy();
        payload(added).put("invoice_no", "INV-7QX2-A-0003");
        assertEquals(List.of("conflict"), push(ownerToken, added));
        assertFalse(pulled(ownerToken, sale).has("invoice_no"));

        ObjectNode numbered = creditSale(owner, text("INV-7QX2-A-0004"));
        assertEquals(List.of(), push(ownerToken, numbered));
        assertEquals(List.of(), push(ownerToken, numbered.deepCopy()), "a retry is accepted");
        ObjectNode changed = numbered.deepCopy();
        payload(changed).put("invoice_no", "INV-7QX2-A-0005");
        assertEquals(List.of("conflict"), push(ownerToken, changed));
        assertEquals("INV-7QX2-A-0004", pulled(ownerToken, numbered).get("invoice_no").textValue());
    }

    @Test
    void theSameNumberOnTwoSalesIsStoredTwice() {
        ObjectNode one = creditSale(owner, text("INV-7QX2-A-0006"));
        ObjectNode two = creditSale(seller, text("INV-7QX2-A-0006"));
        assertEquals(List.of(), push(ownerToken, one));
        assertEquals(List.of(), push(sellerToken, two));
        assertEquals("INV-7QX2-A-0006", pulled(ownerToken, one).get("invoice_no").textValue());
        assertEquals("INV-7QX2-A-0006", pulled(ownerToken, two).get("invoice_no").textValue());
    }
}
