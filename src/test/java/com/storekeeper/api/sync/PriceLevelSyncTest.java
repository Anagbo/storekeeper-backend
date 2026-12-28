package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Price levels, item prices and the levels customers and sales name (contract/README.md "Price levels"). */
@QuarkusTest
class PriceLevelSyncTest {

    /** The time of the fixtures' things; a change made later in a test is {@code AT + n}. */
    static final long AT = 1796022000000L;

    static final List<String> OK = List.of();
    static final List<String> INVALID = List.of("invalid");

    @Inject
    AgroalDataSource database;

    final UUID device = UUID.randomUUID();
    final UUID shop = UUID.randomUUID();
    final UUID staff = UUID.randomUUID();
    String owner;
    String salesperson;
    String base;

    @BeforeEach
    void aShopWithItsBaseLevel() throws SQLException {
        owner = TestTokens.owner(shop);
        salesperson = TestTokens.token(staff, Role.SALESPERSON, shop);
        createBase(shop);
        base = only(pull(owner, shop, 0, 500), "priceLevel").get("id").asText();
    }

    // ---- levels

    @Test
    void aLevelAndAnItemPriceRoundTripToBothRoles() {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode level = level("  Wholesale ", AT);
        ObjectNode price = price(product, level, 1000, AT);
        assertEquals(OK, push(product, level, price));
        for (String token : List.of(owner, salesperson)) {
            JsonNode page = pull(token, shop, 0, 500);
            JsonNode data = byId(page, level).get("data");
            assertEquals("Wholesale", data.get("name").asText(), "trimmed");
            assertEquals(level.get("changes").get("createdAt"), data.get("createdAt"));
            assertEquals(1000, byId(page, price).at("/data/pricePesewas").asInt());
            assertEquals(id(product), byId(page, price).at("/data/productId").asText());
            assertEquals(id(level), byId(page, price).at("/data/priceLevelId").asText());
        }
        long cursor = pull(owner, shop, 0, 500).get("cursor").asLong();
        assertEquals(OK, push(product, level, price), "a retry");
        assertEquals(cursor, pull(owner, shop, 0, 500).get("cursor").asLong());
    }

    @Test
    void theSixthActiveLevelIsRefusedUntilOneIsArchived() {
        List<ObjectNode> four = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            ObjectNode l = level("Level " + i, AT);
            four.add(l);
            assertEquals(OK, push(l), "the base level and " + i);
        }
        ObjectNode sixth = level("Level 5", AT);
        assertEquals(INVALID, push(sixth));
        assertEquals(OK, push(change(four.get(0), AT + 1, c -> c.put("name", "Renamed"))), "at the limit");
        assertEquals(OK, push(change(four.get(0), AT + 2, c -> c.put("archivedAt", AT + 2))));
        assertEquals(OK, push(sixth));
        assertEquals(INVALID, push(change(four.get(0), AT + 3, c -> c.putNull("archivedAt"))), "back above the limit");
    }

    @Test
    void anActiveNameIsUniqueWhateverItsCaseAndSpaces() {
        ObjectNode first = level("Wholesale", AT);
        ObjectNode second = level("Market", AT);
        assertEquals(OK, push(first, second));
        for (String same : List.of("Wholesale", "wholeSALE", "  WHOLESALE  ")) {
            assertEquals(INVALID, push(level(same, AT)), same);
            assertEquals(INVALID, push(change(second, AT + 1, c -> c.put("name", same))), same);
        }
        assertEquals(OK, push(change(first, AT + 2, c -> c.put("archivedAt", AT + 2))));
        ObjectNode again = level("wholesale", AT + 3);
        assertEquals(OK, push(again), "an archived level's name is free");
        assertEquals(INVALID, push(change(first, AT + 4, c -> c.putNull("archivedAt"))), "taken meanwhile");

        UUID other = UUID.randomUUID();
        String both = TestTokens.owner(other);
        ObjectNode elsewhere = level("Wholesale", AT).put("shopId", other.toString());
        assertEquals(OK, reasons(push(both, other, List.of(), List.of(elsewhere))), "another shop's names do not count");
    }

    @Test
    void aNameHas1To40CharactersAndNoControlCharacter() {
        assertEquals(OK, push(level("é".repeat(40), AT)));
        for (String bad : List.of("", "   ", "a".repeat(41), "a\nb", "ab\t", "a\u0000b", "a\u0085b")) {
            assertEquals(INVALID, push(level(bad, AT)), bad);
        }
        ObjectNode none = level("x", AT);
        ((ObjectNode) none.get("changes")).putNull("name");
        assertEquals(INVALID, push(none));
        ((ObjectNode) none.get("changes")).remove("name");
        assertEquals(INVALID, push(none));
        ((ObjectNode) none.get("changes")).put("name", 7);
        assertEquals(INVALID, push(none));
    }

    @Test
    void theOtherLevelFieldsHaveTheirTypes() {
        List<Consumer<ObjectNode>> bad = List.of(c -> c.put("sort", 1.5), c -> c.put("sort", "1"), c -> c.putNull("sort"),
                c -> c.put("isBase", "false"), c -> c.putNull("isBase"), c -> c.put("archivedAt", "2026-12-01"),
                c -> c.put("archivedAt", 1796022000L), c -> c.put("deletedAt", AT));
        for (Consumer<ObjectNode> change : bad) {
            ObjectNode l = level("Wholesale", AT);
            change.accept((ObjectNode) l.get("changes"));
            assertEquals(INVALID, push(l), l.toString());
        }
        assertEquals(1, pull(owner, shop, 0, 500).get("things").size(), "nothing is stored");
    }

    @Test
    void onlySortMayChangeOnTheBaseLevelAndThereIsNoSecondOne() {
        assertEquals(OK, push(onBase(1, c -> c.put("sort", 3))));
        List<Consumer<ObjectNode>> bad = List.of(c -> c.put("name", "Retail"), c -> c.put("archivedAt", AT),
                c -> c.put("isBase", false), c -> c.put("deletedAt", AT),
                c -> c.put("sort", 4).put("name", "Retail"));
        for (Consumer<ObjectNode> change : bad) {
            ObjectNode l = onBase(2, change);
            assertEquals(INVALID, push(l), l.toString());
        }
        assertEquals(INVALID, push(change(level("x", AT), AT, c -> c.put("isBase", true).putNull("name"))), "a second");
        assertEquals(INVALID, push(change(level("x", AT), AT, c -> c.put("isBase", true).put("name", "Two"))));
        ObjectNode other = level("Wholesale", AT);
        assertEquals(OK, push(other));
        assertEquals(INVALID, push(change(other, AT + 5, c -> c.put("isBase", true))));

        JsonNode data = byId(pull(owner, shop, 0, 500), onBase(0, c -> { })).get("data");
        assertEquals(3, data.get("sort").asInt());
        assertTrue(data.get("name").isNull() && data.get("archivedAt").isNull() && data.get("isBase").asBoolean());
        assertEquals(OK, push(onBase(6, c -> c.setAll((ObjectNode) data))), "sent again as it is");
    }

    // ---- item prices

    @Test
    void anItemPriceNeedsAnItemAndALevelOfTheShop() throws SQLException {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode level = level("Wholesale", AT);
        ObjectNode customer = thing("customer", AT, c -> { });
        assertEquals(OK, push(product, level, customer));

        UUID other = UUID.randomUUID();
        String theirs = TestTokens.owner(other);
        ObjectNode foreignProduct = thing("product", AT, c -> { }).put("shopId", other.toString());
        ObjectNode foreignLevel = level("Wholesale", AT).put("shopId", other.toString());
        assertEquals(OK, reasons(push(theirs, other, List.of(), List.of(foreignProduct, foreignLevel))));

        assertEquals(INVALID, push(price(foreignProduct, level, 1000, AT)));
        assertEquals(INVALID, push(price(product, foreignLevel, 1000, AT)));
        assertEquals(INVALID, push(price(customer, level, 1000, AT)), "not an item");
        assertEquals(INVALID, push(price(product, product, 1000, AT)), "not a level");
        assertEquals(INVALID, push(price(product, onBase(0, c -> { }), 1000, AT)), "the base price is the item's own");
        assertEquals(OK, push(price(product, level, 0, AT)), "zero is a price");
    }

    @Test
    void anItemPriceIsAWholeAmountOf0OrMoreWithBothIds() {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode level = level("Wholesale", AT);
        assertEquals(OK, push(product, level));
        assertEquals(INVALID, push(price(product, level, -1, AT)));
        assertEquals(List.of("non_integer_money"),
                push(change(price(product, level, 1, AT), AT, c -> c.put("pricePesewas", 10.5))));
        for (String field : List.of("productId", "priceLevelId", "pricePesewas")) {
            ObjectNode missing = price(product, level, 1000, AT);
            ((ObjectNode) missing.get("changes")).remove(field);
            assertEquals(INVALID, push(missing), "no " + field);
            ((ObjectNode) missing.get("changes")).putNull(field);
            assertEquals(INVALID, push(missing), "null " + field);
        }
    }

    @Test
    void anItemHasOnePricePerLevelAndTheRecordKeepsItsItemAndLevel() {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode other = thing("product", AT, c -> { });
        ObjectNode level = level("Wholesale", AT);
        ObjectNode price = price(product, level, 1000, AT);
        assertEquals(OK, push(product, other, level, price));
        ObjectNode second = price(product, level, 900, AT + 1);
        assertEquals(INVALID, push(second));
        // The ids in capitals are the same ids.
        assertEquals(INVALID, push(change(second, AT + 1, c -> c.put("productId", id(product).toUpperCase())
                .put("priceLevelId", id(level).toUpperCase()).put("pricePesewas", 900))));
        assertEquals(OK, push(change(price, AT + 1, c -> c.put("pricePesewas", 950))));
        assertEquals(INVALID, push(change(price, AT + 2, c -> c.put("productId", id(other)))));
        assertEquals(OK, push(change(price, AT + 3, c -> c.put("deletedAt", AT + 3))));
        assertEquals(OK, push(second), "the first was removed");
        assertEquals(INVALID, push(change(price, AT + 4, c -> c.putNull("deletedAt"))), "and cannot come back beside it");
    }

    @Test
    void anArchivedLevelTakesNoNewItemPriceButOneSetBeforeTheArchiveIsKept() {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode other = thing("product", AT, c -> { });
        ObjectNode level = level("Wholesale", AT);
        ObjectNode price = price(product, level, 1000, AT);
        assertEquals(OK, push(product, other, level, price));
        assertEquals(OK, push(change(level, AT + 100, c -> c.put("archivedAt", AT + 100))));
        assertEquals(INVALID, push(price(other, level, 1000, AT + 100)));
        assertEquals(INVALID, push(change(price, AT + 101, c -> c.put("pricePesewas", 1))));
        assertEquals(OK, push(change(price, AT + 99, c -> c.put("pricePesewas", 990))), "set offline before");
        assertEquals(OK, push(change(price, AT + 102, c -> c.put("deletedAt", AT + 102))), "removing is always fine");
        assertEquals("Wholesale", byId(pull(salesperson, shop, 0, 500), level).at("/data/name").asText(),
                "an archived level still comes back");
    }

    // ---- customers

    @Test
    void aCustomersLevelIsOneOfTheShopsAndMayBeSetByASalesperson() {
        ObjectNode level = level("Wholesale", AT);
        ObjectNode customer = thing("customer", AT, c -> { });
        assertEquals(OK, push(level, customer));
        assertEquals(OK, pushAs(salesperson, change(customer, AT + 1, c -> c.put("priceLevelId", id(level)))));
        assertEquals(INVALID, push(change(customer, AT + 2, c -> c.put("priceLevelId", UUID.randomUUID().toString()))));
        assertEquals(INVALID, push(change(customer, AT + 2, c -> c.put("priceLevelId", "wholesale"))));
        assertEquals(INVALID, push(change(customer, AT + 2, c -> c.put("priceLevelId", 1))));

        assertEquals(OK, push(change(level, AT + 10, c -> c.put("archivedAt", AT + 10))));
        assertEquals(OK, push(change(customer, AT + 11, c -> c.put("name", "Ama B").put("priceLevelId", id(level)))),
                "the level the customer has already");
        ObjectNode late = thing("customer", AT + 11, c -> c.put("priceLevelId", id(level)));
        assertEquals(INVALID, push(late));
        assertEquals(OK, push(thing("customer", AT + 9, c -> c.put("priceLevelId", id(level)))), "made before");
        assertEquals(OK, push(change(customer, AT + 12, c -> c.putNull("priceLevelId"))));
        assertTrue(byId(pull(owner, shop, 0, 500), customer).at("/data/priceLevelId").isNull());
    }

    @Test
    void aCustomersTwoLevelsAreStoredAndPulledBackAlsoFromASalesperson() {
        ObjectNode wholesale = level("Wholesale", AT);
        ObjectNode distributor = level("Distributor", AT);
        ObjectNode customer = Fixtures.load("things/customer.json").put("id", UUID.randomUUID().toString())
                .put("shopId", shop.toString()).put("at", AT).put("deviceId", device.toString());
        ObjectNode changes = (ObjectNode) customer.get("changes");
        assertEquals(2, changes.get("allowedPriceLevelIds").size(), "the contract's example");
        changes.putArray("allowedPriceLevelIds").add(id(wholesale)).add(id(distributor).toUpperCase());
        assertEquals(OK, pushAs(owner, wholesale, distributor));
        assertEquals(OK, pushAs(salesperson, customer));
        for (String token : List.of(owner, salesperson)) {
            assertEquals(List.of(id(wholesale), id(distributor)),
                    texts(byId(pull(token, shop, 0, 500), customer).at("/data/allowedPriceLevelIds")));
        }
        assertEquals(OK, push(change(customer, AT + 1, c -> c.putArray("allowedPriceLevelIds").add(id(distributor)))));
        assertEquals(List.of(id(distributor)),
                texts(byId(pull(owner, shop, 0, 500), customer).at("/data/allowedPriceLevelIds")),
                "the whole array is one value");
        // No cross-check with the level a sale starts at.
        assertEquals(OK, push(change(customer, AT + 2, c -> c.put("priceLevelId", id(wholesale)))));
        assertEquals(OK, push(change(customer, AT + 3, c -> c.putNull("allowedPriceLevelIds"))));
        assertTrue(byId(pull(owner, shop, 0, 500), customer).at("/data/allowedPriceLevelIds").isNull());
    }

    @Test
    void aCustomerWithoutTheListIsStoredWithoutIt() {
        ObjectNode customer = thing("customer", AT, c -> c.remove("allowedPriceLevelIds"));
        assertEquals(OK, push(customer));
        assertEquals(OK, push(change(customer, AT + 1, c -> c.put("phone", "0200000000"))));
        assertFalse(byId(pull(owner, shop, 0, 500), customer).get("data").has("allowedPriceLevelIds"));
    }

    @Test
    void aListedLevelIsOneOfTheShopsAndListedOnce() {
        ObjectNode level = level("Wholesale", AT);
        ObjectNode customer = thing("customer", AT, c -> { });
        assertEquals(OK, push(level, customer));
        UUID other = UUID.randomUUID();
        ObjectNode theirs = level("Wholesale", AT).put("shopId", other.toString());
        assertEquals(OK, reasons(push(TestTokens.owner(other), other, List.of(), List.of(theirs))));

        List<Consumer<ArrayNode>> bad = List.of(
                a -> a.add(UUID.randomUUID().toString()),
                a -> a.add(id(theirs)),
                a -> a.add(id(level)).add(id(theirs)),
                a -> a.add(id(level)).add(id(level)),
                a -> a.add(id(level)).add(id(level).toUpperCase()),
                a -> a.add("wholesale"),
                a -> a.add(1),
                a -> a.addNull());
        for (Consumer<ArrayNode> list : bad) {
            ObjectNode edit = change(customer, AT + 1, c -> list.accept(c.putArray("allowedPriceLevelIds")));
            assertEquals(INVALID, push(edit), edit.toString());
        }
        assertEquals(INVALID, push(change(customer, AT + 1, c -> c.put("allowedPriceLevelIds", id(level)))),
                "not an array");
        assertEquals(List.of(),
                texts(byId(pull(owner, shop, 0, 500), customer).at("/data/allowedPriceLevelIds")), "nothing stored");

        // A restore looks nothing up: the levels may arrive after the customer.
        ObjectNode early = thing("customer", AT, c -> c.putArray("allowedPriceLevelIds").add(UUID.randomUUID().toString()));
        ObjectNode batch = Fixtures.batch(shop, device, List.of(), List.of(early)).put("restore", true);
        assertEquals(OK, reasons(send(owner, batch)));
    }

    @Test
    void aListHoldsAtMost20IdsAndArchivedOnesToo() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i <= PriceLevels.MAX_ALLOWED_LEVELS; i++) {
            ObjectNode archived = level("Old " + i, AT);
            ((ObjectNode) archived.get("changes")).put("archivedAt", AT);
            assertEquals(OK, push(archived));
            ids.add(id(archived));
        }
        assertEquals(20, PriceLevels.MAX_ALLOWED_LEVELS);
        assertEquals(INVALID, push(thing("customer", AT + 1, c -> ids.forEach(c.putArray("allowedPriceLevelIds")::add))),
                "the 21st");
        ids.remove(20);
        assertEquals(OK, push(thing("customer", AT + 1, c -> ids.forEach(c.putArray("allowedPriceLevelIds")::add))),
                "20, all archived");
    }

    @Test
    void anArchivedStartingLevelNeverBlocksALaterEditButCannotBeChosen() {
        ObjectNode level = level("Wholesale", AT);
        ObjectNode customer = thing("customer", AT,
                c -> c.put("priceLevelId", id(level)).putArray("allowedPriceLevelIds").add(id(level)));
        ObjectNode onBaseLevel = thing("customer", AT, c -> c.put("priceLevelId", base));
        assertEquals(OK, push(level, customer, onBaseLevel));
        assertEquals(OK, push(change(level, AT + 10, c -> c.put("archivedAt", AT + 10))));

        assertEquals(OK, push(change(customer, AT + 11, c -> c.put("phone", "0200000001"))));
        assertEquals(OK, push(change(customer, AT + 12, c -> c.put("phone", "0200000002")
                .put("priceLevelId", id(level)).putArray("allowedPriceLevelIds").add(id(level)))));
        assertEquals("0200000002", byId(pull(owner, shop, 0, 500), customer).at("/data/phone").asText());

        assertEquals(INVALID, push(change(onBaseLevel, AT + 11, c -> c.put("priceLevelId", id(level)))), "changed to it");

        // Sent with a time older than the stored choice, it changes nothing, so the rest is kept.
        assertEquals(OK, push(change(onBaseLevel, AT + 30, c -> c.put("priceLevelId", base))));
        assertEquals(OK, push(change(onBaseLevel, AT + 20,
                c -> c.put("priceLevelId", id(level)).put("phone", "0200000003"))));
        JsonNode data = byId(pull(owner, shop, 0, 500), onBaseLevel).get("data");
        assertEquals(base, data.get("priceLevelId").asText());
        assertEquals("0200000003", data.get("phone").asText());
    }

    // ---- sales

    @Test
    void aSaleAtALevelIsStoredAsSentAlsoFromASalesperson() {
        ObjectNode level = level("Wholesale", AT);
        assertEquals(OK, push(level));
        ObjectNode sale = sale(level, AT);
        assertEquals(OK, pushSale(sale));
        ObjectNode theirs = sale(level, AT).put("actorId", staff.toString());
        setLines(theirs, lines -> lines.forEach(l -> ((ObjectNode) l).putNull("cost_at_sale_pesewas")));
        assertEquals(OK, reasons(push(salesperson, shop, List.of(theirs), List.of())),
                "never checked against change_sale_price_level");
        JsonNode events = pull(owner, shop, 0, 500).get("events");
        assertEquals(sale.get("payload"), events.get(0).get("payload"));
        assertEquals(theirs.get("payload"), events.get(1).get("payload"));
    }

    @Test
    void aSalesLevelsAreTheShopsAndItsSourcesAreKnown() {
        ObjectNode level = level("Wholesale", AT);
        assertEquals(OK, push(level));
        for (String field : List.of("priceLevelId", "priceSource")) {
            for (String bad : List.of(UUID.randomUUID().toString(), "typed", "")) {
                ObjectNode sale = sale(level, AT);
                setLines(sale, lines -> ((ObjectNode) lines.get(1)).put(field, bad));
                assertEquals(INVALID, pushSale(sale), field + " " + bad);
            }
        }
        ObjectNode unknown = sale(level, AT);
        payload(unknown).put("priceLevelId", UUID.randomUUID().toString());
        assertEquals(INVALID, pushSale(unknown));
        ObjectNode number = sale(level, AT);
        payload(number).put("priceLevelId", 5);
        assertEquals(INVALID, pushSale(number));
        for (String source : List.of("level", "fallback", "manual")) {
            ObjectNode sale = sale(level, AT);
            setLines(sale, lines -> ((ObjectNode) lines.get(0)).put("priceSource", source));
            assertEquals(OK, pushSale(sale), source);
        }
        assertEquals(OK, pushSale(sale(onBase(0, c -> { }), AT)), "the base level by its id");
    }

    @Test
    void theLinesOfEverySaleKindMayBeAtDifferentLevels() {
        ObjectNode wholesale = level("Wholesale", AT);
        ObjectNode distributor = level("Distributor", AT);
        assertEquals(OK, push(wholesale, distributor));
        List<ObjectNode> sent = new ArrayList<>();
        for (String startsAt : List.of(id(wholesale), base)) { // one line differs from the sale, then both
            for (ObjectNode sale : everySaleKind(mixedSale(wholesale, distributor))) {
                payload(sale).put("priceLevelId", startsAt);
                assertEquals(OK, pushSale(sale), sale.toString());
                sent.add(sale);
            }
        }
        JsonNode events = pull(owner, shop, 0, 500).get("events");
        assertEquals(sent.size(), events.size());
        for (int i = 0; i < sent.size(); i++) {
            assertEquals(sent.get(i).get("payload"), events.get(i).get("payload"), "stored as sent");
        }
    }

    @Test
    void oneLineAtALevelThatIsNotTheShopsRefusesTheSale() {
        ObjectNode wholesale = level("Wholesale", AT);
        ObjectNode distributor = level("Distributor", AT);
        assertEquals(OK, push(wholesale, distributor));
        UUID other = UUID.randomUUID();
        ObjectNode theirs = level("Wholesale", AT).put("shopId", other.toString());
        assertEquals(OK, reasons(push(TestTokens.owner(other), other, List.of(), List.of(theirs))));

        for (String notOurs : List.of(UUID.randomUUID().toString(), id(theirs))) {
            for (int line : List.of(0, 1)) {
                for (ObjectNode sale : everySaleKind(mixedSale(wholesale, distributor))) {
                    setLines(sale, lines -> ((ObjectNode) lines.get(line)).put("priceLevelId", notOurs));
                    assertEquals(INVALID, pushSale(sale), sale.toString());
                }
            }
        }
        assertEquals(0, pull(owner, shop, 0, 500).get("events").size(), "nothing is stored");
    }

    @Test
    void aSaleFromAnOlderAppIsAcceptedAndStoredAsSent() {
        ObjectNode old = Fixtures.record("events/transaction.json", shop);
        assertFalse(old.toString().contains("priceLevelId") || old.toString().contains("priceSource"));
        assertEquals(OK, pushSale(old));
        assertEquals(OK, pushSale(old), "and its retry, with nothing filled in by the server");
        ObjectNode nulls = sale(level("x", AT), AT);
        payload(nulls).putNull("priceLevelId");
        setLines(nulls, lines -> lines.forEach(l -> ((ObjectNode) l).putNull("priceLevelId").putNull("priceSource")));
        assertEquals(OK, pushSale(nulls));
        assertEquals(old.get("payload"), pull(owner, shop, 0, 500).get("events").get(0).get("payload"));
        ObjectNode oldCustomer = thing("customer", AT, c -> c.remove("priceLevelId"));
        assertEquals(OK, push(oldCustomer));
    }

    @Test
    void aSaleNamingAnArchivedLevelOfTheShopIsAlwaysAccepted() {
        ObjectNode level = level("Wholesale", AT);
        ObjectNode product = thing("product", AT, c -> { });
        assertEquals(OK, push(level, product));
        assertEquals(OK, push(change(level, AT + 100, c -> c.put("archivedAt", AT + 100))));
        for (long createdAt : List.of(AT + 99, AT + 100, AT + 101)) {
            assertEquals(OK, pushSale(sale(level, createdAt)), "made at " + createdAt);
        }
        for (String type : List.of("installment_sale", "installment_addon")) {
            ObjectNode sale = sale(level, AT + 101);
            payload(sale).put("type", type);
            assertEquals(OK, pushSale(sale), type);
        }
        ObjectNode lineOnly = sale(level, AT + 101);
        payload(lineOnly).remove("priceLevelId");
        assertEquals(OK, pushSale(lineOnly), "only a line names it");

        // The archive still stops new things.
        assertEquals(INVALID, push(price(product, level, 1000, AT + 101)));
        assertEquals(INVALID, push(thing("customer", AT + 101, c -> c.put("priceLevelId", id(level)))));

        UUID other = UUID.randomUUID();
        ObjectNode theirs = level("Wholesale", AT).put("shopId", other.toString());
        assertEquals(OK, reasons(push(TestTokens.owner(other), other, List.of(), List.of(theirs))));
        ObjectNode unknown = level("Never pushed", AT);
        for (ObjectNode notOurs : List.of(theirs, unknown)) {
            assertEquals(INVALID, pushSale(sale(notOurs, AT + 101)));
            ObjectNode onALine = sale(level, AT + 101);
            setLines(onALine, lines -> ((ObjectNode) lines.get(1)).put("priceLevelId", id(notOurs)));
            assertEquals(INVALID, pushSale(onALine), "a line's level counts too");
        }
    }

    @Test
    void aSaleStoredAlreadyIsAcceptedAgainAfterItsLevelIsArchivedAtAnEarlierTime() {
        ObjectNode level = level("Wholesale", AT);
        ObjectNode sale = sale(level, AT + 200);
        assertEquals(OK, push(level));
        assertEquals(OK, pushSale(sale));
        assertEquals(OK, push(change(level, AT + 100, c -> c.put("archivedAt", AT + 100))));
        assertEquals(OK, pushSale(sale), "a retry whose first answer was lost");
        assertEquals(OK, pushSale(sale(level, AT + 200)), "and a new one");
    }

    // ---- order, roles, restore

    @Test
    void levelsAreStoredFirstAndItemPricesLastWhateverTheBatchOrder() {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode level = level("Wholesale", AT);
        ObjectNode price = price(product, level, 1000, AT);
        ObjectNode customer = thing("customer", AT, c -> c.put("priceLevelId", id(level)));
        ObjectNode sale = sale(level, AT);
        long since = pull(owner, shop, 0, 500).get("cursor").asLong();
        JsonNode res = push(owner, shop, List.of(sale), List.of(price, customer, product, level));
        assertEquals(List.of(id(sale), id(price), id(customer), id(product), id(level)), texts(res.get("acceptedIds")),
                "the answer keeps the batch's order");

        List<String> order = new ArrayList<>();
        JsonNode page;
        do { // one record at a time
            page = pull(owner, shop, since, 1);
            assertEquals(1, page.get("events").size() + page.get("things").size());
            page.get("events").forEach(e -> order.add(e.get("id").asText()));
            page.get("things").forEach(t -> order.add(t.get("id").asText()));
            since = page.get("cursor").asLong();
        } while (page.get("hasMore").asBoolean());
        assertEquals(List.of(id(level), id(sale), id(customer), id(product), id(price)), order);
    }

    @Test
    void aSalespersonMayPushNeitherKind() {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode level = level("Wholesale", AT);
        assertEquals(OK, push(product, level));
        assertEquals(Collections.nCopies(3, "owner_only"), pushAs(salesperson, level("Market", AT),
                onBase(1, c -> c.put("sort", 2)), price(product, level, 1, AT)));
        for (String kind : List.of("priceLevel", "itemPrice")) {
            assertEquals(Set.of(Capability.MANAGE_PRICE_LEVELS), RolePermissions.neededForThing(kind,
                    Fixtures.JSON.createObjectNode().put("deletedAt", AT)));
        }
    }

    @Test
    void aRestoreIntoANewlyRegisteredShopFindsTheSameBaseLevelInAnyOrder() throws SQLException {
        ObjectNode product = thing("product", AT, c -> { });
        ObjectNode level = level("Wholesale", AT);
        assertEquals(OK, push(product, level, price(product, level, 1000, AT), onBase(1, c -> c.put("sort", 7))));
        assertEquals(OK, push(change(level, AT + 100, c -> c.put("archivedAt", AT + 100))));
        assertEquals(OK, pushSale(sale(level, AT + 101)), "a sale after the archive");
        JsonNode before = pull(owner, shop, 0, 500);

        // The wipe: the shop's records are gone, and registering it again made its base level.
        try (Connection c = database.getConnection()) {
            for (String table : List.of("event", "thing")) {
                try (var ps = c.prepareStatement("DELETE FROM " + table + " WHERE shop_id = ?")) {
                    ps.setObject(1, shop);
                    ps.executeUpdate();
                }
            }
        }
        createBase(shop);

        List<ObjectNode> things = new ArrayList<>();
        for (JsonNode t : before.get("things")) {
            ObjectNode sent = Fixtures.JSON.createObjectNode().put("id", t.get("id").asText())
                    .put("shopId", shop.toString()).put("kind", t.get("kind").asText())
                    .put("deviceId", device.toString()).put("at", t.get("updatedAt").asLong());
            sent.set("changes", t.get("data"));
            things.add(sent);
        }
        ObjectNode event = before.get("events").get(0).deepCopy();
        event.remove(List.of("seq", "receivedAt"));
        ObjectNode sales = Fixtures.batch(shop, device, List.of(event), List.of()).put("restore", true);
        assertEquals(OK, reasons(send(owner, sales)), "a sale before its level");
        Collections.reverse(things);
        for (ObjectNode t : things) { // the item price before its item and level
            ObjectNode batch = Fixtures.batch(shop, device, List.of(), List.of(t)).put("restore", true);
            assertEquals(OK, reasons(send(owner, batch)), t.toString());
        }
        JsonNode after = pull(owner, shop, 0, 500);
        assertEquals(before.get("things").size(), after.get("things").size());
        for (JsonNode t : before.get("things")) {
            assertEquals(t.get("data"), byId(after, t).get("data"));
        }
        assertEquals(7, byId(after, onBase(0, c -> { })).at("/data/sort").asInt(), "the owner's order is back");
    }

    // ---- helpers

    void createBase(UUID shopId) throws SQLException {
        try (Connection c = database.getConnection()) {
            PriceLevels.createBase(c, shopId);
        }
    }

    ObjectNode thing(String kind, long at, Consumer<ObjectNode> change) {
        ObjectNode t = Fixtures.record("things/" + kind + ".json", shop).put("at", at)
                .put("deviceId", device.toString());
        change.accept((ObjectNode) t.get("changes"));
        return t;
    }

    ObjectNode level(String name, long at) {
        return thing("priceLevel", at, c -> c.put("name", name));
    }

    ObjectNode price(JsonNode product, JsonNode level, long pesewas, long at) {
        return thing("itemPrice", at, c -> c.put("productId", id(product)).put("priceLevelId", id(level))
                .put("pricePesewas", pesewas));
    }

    /** A later change of the same record, holding only the given fields. */
    static ObjectNode change(ObjectNode of, long at, Consumer<ObjectNode> change) {
        ObjectNode t = of.deepCopy().put("at", at);
        change.accept(t.putObject("changes"));
        return t;
    }

    ObjectNode onBase(long later, Consumer<ObjectNode> change) {
        return change(level("x", AT).put("id", base), AT + later, change);
    }

    /** The fixture sale at {@code level}, made at {@code createdAt}. */
    ObjectNode sale(JsonNode level, long createdAt) {
        ObjectNode sale = Fixtures.record("events/transaction-price-level.json", shop).put("createdAt", createdAt);
        payload(sale).put("priceLevelId", id(level));
        setLines(sale, lines -> lines.forEach(l -> ((ObjectNode) l).put("priceLevelId", id(level))));
        return sale;
    }

    /** The contract's mixed sale, its first line at {@code first} and its second at {@code second}. */
    ObjectNode mixedSale(JsonNode first, JsonNode second) {
        ObjectNode sale = Fixtures.record("events/transaction-price-level-mixed.json", shop);
        payload(sale).put("priceLevelId", id(first));
        setLines(sale, lines -> {
            assertEquals(2, lines.size());
            ((ObjectNode) lines.get(0)).put("priceLevelId", id(first));
            ((ObjectNode) lines.get(1)).put("priceLevelId", id(second));
        });
        return sale;
    }

    /** The sale as a cash, MoMo, credit and instalment sale and an instalment add-on, each with its own id. */
    static List<ObjectNode> everySaleKind(ObjectNode cash) {
        ObjectNode momo = cash.deepCopy();
        payload(momo).put("payment_method", "momo").put("cashReceivedPesewas", 0).put("momoReceivedPesewas", 2900);
        ObjectNode credit = cash.deepCopy();
        payload(credit).put("payment_method", "credit").put("cashReceivedPesewas", 0)
                .put("signedAmountPesewas", 2900).put("customerId", UUID.randomUUID().toString());
        ObjectNode instalment = credit.deepCopy();
        payload(instalment).put("type", "installment_sale");
        ObjectNode addOn = credit.deepCopy();
        payload(addOn).put("type", "installment_addon");
        List<ObjectNode> sales = List.of(cash.deepCopy(), momo, credit, instalment, addOn);
        sales.forEach(s -> s.put("id", UUID.randomUUID().toString()));
        return sales;
    }

    static ObjectNode payload(ObjectNode event) {
        return (ObjectNode) event.get("payload");
    }

    static void setLines(ObjectNode sale, Consumer<ArrayNode> change) {
        ArrayNode lines = (ArrayNode) SyncContractTest.json(payload(sale).get("items_json").asText());
        change.accept(lines);
        payload(sale).put("items_json", lines.toString());
    }

    static String id(JsonNode record) {
        return record.get("id").asText();
    }

    List<String> push(ObjectNode... things) {
        return pushAs(owner, things);
    }

    List<String> pushAs(String token, ObjectNode... things) {
        return reasons(push(token, shop, List.of(), List.of(things)));
    }

    List<String> pushSale(ObjectNode sale) {
        return reasons(push(owner, shop, List.of(sale), List.of()));
    }

    JsonNode push(String token, UUID shopId, List<ObjectNode> events, List<ObjectNode> things) {
        return send(token, Fixtures.batch(shopId, device, events, things));
    }

    static JsonNode send(String token, ObjectNode batch) {
        return SyncContractTest.json(given().auth().oauth2(token).contentType(ContentType.JSON)
                .body(batch.toString()).post("/v1/sync/push").then().statusCode(200).extract().asString());
    }

    static JsonNode pull(String token, UUID shopId, long since, int limit) {
        return SyncContractTest.json(given().auth().oauth2(token).queryParam("shopId", shopId.toString())
                .queryParam("since", since).queryParam("limit", limit).get("/v1/sync/pull")
                .then().statusCode(200).extract().asString());
    }

    static List<String> reasons(JsonNode res) {
        return res.get("rejected").findValuesAsText("reason");
    }

    static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    static JsonNode byId(JsonNode page, JsonNode record) {
        return RestorePushTest.byId(page.get("things"), id(record));
    }

    static JsonNode only(JsonNode page, String kind) {
        assertEquals(1, page.get("things").size(), page.toString());
        assertEquals(kind, page.get("things").get(0).get("kind").asText());
        return page.get("things").get(0);
    }

}
