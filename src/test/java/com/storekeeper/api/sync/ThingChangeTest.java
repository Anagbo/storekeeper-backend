package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import com.storekeeper.api.access.TestTokens;
import com.storekeeper.api.auth.AccessTokens;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What a push writes to {@code thing_change}: every real change of a price or a cost, and nothing else. */
@QuarkusTest
class ThingChangeTest {

    static final long T = 1796022000000L;

    @Inject
    AgroalDataSource database;

    final UUID shop = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final UUID item = UUID.randomUUID();
    final UUID customer = UUID.randomUUID();
    final UUID phone = UUID.randomUUID();
    String ownerToken;

    @BeforeEach
    void anItemAndACustomer() throws SQLException {
        TestTokens.token(owner, Role.OWNER, shop);
        ownerToken = AccessTokens.signToken(owner, Role.OWNER, List.of(shop), phone).token();
        run("UPDATE app_user SET name = 'Ama Mensah' WHERE id = '" + owner + "'");
        push(thing("product", item, T, "{\"name\":\"Milo 400g\",\"defaultPricePesewas\":1200,\"deletedAt\":null}"),
                thing("customer", customer, T, "{\"name\":\"Kojo\",\"phone\":\"0241234567\",\"deletedAt\":null}"));
        assertEquals(List.of(), rows(), "a new item's first price is no change");
    }

    @Test
    void aPriceUpAndDown() throws SQLException {
        push(product(1, "{\"defaultPricePesewas\":1300}"));
        push(product(2, "{\"defaultPricePesewas\":1100}"));
        assertEquals(List.of("price item Milo 400g 1200>1300", "price item Milo 400g 1300>1100"), rows());
    }

    @Test
    void aCostSetForTheFirstTimeChangedAndTakenAway() throws SQLException {
        push(product(1, "{\"cost_price_pesewas\":900}"));
        push(product(2, "{\"cost_price_pesewas\":0}"));
        push(product(3, "{\"cost_price_pesewas\":null}"));
        push(product(4, "{\"cost_price_pesewas\":null}"));
        assertEquals(List.of("cost item Milo 400g ->900", "cost item Milo 400g 900>0", "cost item Milo 400g 0>-"),
                rows());
    }

    /** The name the app reads decides; a cost under another spelling is still a cost. */
    @Test
    void aCostInAnotherSpelling() throws SQLException {
        push(product(1, "{\"costPricePesewas\":800}"));
        push(product(2, "{\"cost_price_pesewas\":900}"));
        push(product(3, "{\"cost_price_pesewas\":950}"));
        assertEquals(List.of("cost item Milo 400g ->800", "cost item Milo 400g 800>900", "cost item Milo 400g 900>950"),
                rows());
    }

    @Test
    void theRowSaysWhoOnWhichPhoneAndWhen() throws SQLException {
        long before = Instant.now().toEpochMilli();
        // The record names no person, and a phone that is not the one of the token.
        push(product(5000, "{\"name\":\"Milo tin\",\"defaultPricePesewas\":1300}"));
        assertEquals(List.of("price item Milo tin 1200>1300"), rows(), "the name it has with this change");
        assertEquals(List.of(owner + " Ama Mensah " + phone + " " + item + " " + (T + 5000)), read(
                "SELECT concat_ws(' ', by_id, by_name, device_id, thing_id, (extract(epoch FROM at) * 1000)::bigint)"));
        long received = Long.parseLong(read("SELECT (extract(epoch FROM received_at) * 1000)::bigint").get(0));
        assertTrue(received >= before - 1 && received <= Instant.now().toEpochMilli() + 1, "arrived at " + received);
    }

    @Test
    void noRowWithoutARealChange() throws SQLException {
        push(product(10, "{\"defaultPricePesewas\":1300}"));
        List<String> one = List.of("price item Milo 400g 1200>1300");
        assertEquals(one, rows());

        push(product(20, "{\"defaultPricePesewas\":1300}")); // the same value again
        push(product(5, "{\"defaultPricePesewas\":1250}")); // an older change that arrives late
        push(product(30, "{\"name\":\"Milo 500g\",\"lowStockAtMilli\":3000,\"trackStock\":false}"));
        push(thing("customer", customer, T + 40, "{\"name\":\"Kojo A.\",\"phone\":\"0200000000\"}"));
        push(thing("shop", shop, T + 50, "{\"name\":\"New name\",\"requireItems\":true}"));
        assertEquals(one, rows());
    }

    @Test
    void theSamePushTwice() throws SQLException {
        ObjectNode[] batch = {product(1, "{\"defaultPricePesewas\":1300,\"cost_price_pesewas\":900}"),
                thing("customer", customer, T + 1, "{\"deletedAt\":" + (T + 1) + "}")};
        push(batch);
        List<String> first = rows();
        assertEquals(List.of("price item Milo 400g 1200>1300", "cost item Milo 400g ->900", "deleted customer Kojo"),
                first);
        push(batch);
        assertEquals(first, rows());
    }

    @Test
    void twoChangesOfOneItemInOnePush() throws SQLException {
        push(product(1, "{\"defaultPricePesewas\":1300}"), product(2, "{\"defaultPricePesewas\":1400}"));
        assertEquals(List.of("price item Milo 400g 1200>1300", "price item Milo 400g 1300>1400"), rows());
    }

    @Test
    void anItemAndACustomerDeletedAndBroughtBack() throws SQLException {
        push(product(1, "{\"deletedAt\":" + (T + 1) + ",\"defaultPricePesewas\":1}"),
                thing("customer", customer, T + 1, "{\"deletedAt\":" + (T + 1) + "}"));
        push(product(2, "{\"deletedAt\":" + (T + 2) + "}")); // deleted already
        push(product(3, "{\"deletedAt\":null}"), thing("customer", customer, T + 3, "{\"deletedAt\":null}"));
        assertEquals(List.of("price item Milo 400g 1200>1", "deleted item Milo 400g", "deleted customer Kojo",
                "restored item Milo 400g", "restored customer Kojo"), rows());
    }

    @Test
    void thePriceOfAnItemAtALevel() throws SQLException {
        UUID level = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID newItem = UUID.randomUUID();
        UUID price = UUID.randomUUID();
        // A new item with its level price, the price first: nothing changed.
        push(itemPrice(UUID.randomUUID(), T, newItem, level, 700), thing("priceLevel", level, T, "{\"name\":\"Wholesale\"}"),
                thing("product", newItem, T, "{\"name\":\"Sugar\",\"defaultPricePesewas\":800}"),
                thing("priceLevel", other, T, "{\"name\":\"Distributor\"}"));
        assertEquals(List.of(), rows());

        push(itemPrice(price, T + 1, item, level, 1000)); // the item was there: until now 1200 counted
        push(thing("itemPrice", price, T + 2, "{\"pricePesewas\":900}"));
        push(thing("itemPrice", price, T + 2, "{\"pricePesewas\":900}"));
        push(thing("itemPrice", price, T + 3, "{\"deletedAt\":" + (T + 3) + "}"));
        push(thing("itemPrice", price, T + 4, "{\"pricePesewas\":950}")); // deleted: it counts nowhere
        push(thing("itemPrice", price, T + 5, "{\"deletedAt\":null}"));
        assertEquals(List.of("level_price item Milo 400g Wholesale ->1000", "level_price item Milo 400g Wholesale 1000>900",
                "level_price item Milo 400g Wholesale 900>-", "level_price item Milo 400g Wholesale ->950"), rows());
        assertEquals(List.of(item + " " + level), read("SELECT DISTINCT thing_id || ' ' || level_id"));
    }

    @Test
    void whoMayNotChangeItLeavesNoRow() throws SQLException {
        UUID staff = UUID.randomUUID();
        String staffToken = TestTokens.token(staff, Role.SALESPERSON, shop);
        for (ObjectNode change : List.of(product(1, "{\"defaultPricePesewas\":1300}"),
                product(1, "{\"cost_price_pesewas\":900}"), product(1, "{\"deletedAt\":" + (T + 1) + "}"),
                thing("customer", customer, T + 1, "{\"deletedAt\":" + (T + 1) + "}"))) {
            assertEquals("owner_only", reason(staffToken, change));
        }
        TestPlans.put(owner, "free");
        assertEquals("not_in_plan", reason(ownerToken, product(1, "{\"cost_price_pesewas\":900}")));
        assertEquals(List.of(), rows());
    }

    @Test
    void aRestorePushLeavesNoRow() throws SQLException {
        ObjectNode batch = Fixtures.batch(shop, phone, List.of(), List.of(product(1, "{\"defaultPricePesewas\":1300}")));
        assertEquals(0, SalespersonPullTest.push(ownerToken, batch.put("restore", true)).get("rejected").size());
        assertEquals(List.of(), rows());
        assertEquals("1300", storedPrice());
    }

    /** 200 items, price and cost: 400 rows, in the order of the push, from one statement. */
    @Test
    void twoHundredItemsInOnePushAreKeptWithOneStatement() throws SQLException {
        UUID[] items = IntStream.range(0, 200).mapToObj(i -> UUID.randomUUID()).toArray(UUID[]::new);
        push(IntStream.range(0, 200).mapToObj(i -> thing("product", items[i], T,
                "{\"name\":\"Item " + i + "\",\"defaultPricePesewas\":100}")).toArray(ObjectNode[]::new));
        assertEquals(List.of(), rows());
        push(IntStream.range(0, 200).mapToObj(i -> thing("product", items[i], T + 1,
                "{\"defaultPricePesewas\":" + (1000 + i) + ",\"cost_price_pesewas\":" + i + "}"))
                .toArray(ObjectNode[]::new));
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            expected.add("price item Item " + i + " 100>" + (1000 + i));
            expected.add("cost item Item " + i + " ->" + i);
        }
        assertEquals(expected, rows());
        // PostgreSQL marks every row with the transaction and the statement that made it.
        assertEquals(1, new java.util.HashSet<>(read("SELECT xmin::text || ' ' || cmin::text")).size());
    }

    /** The thing and its row stand or fall together, wherever the push breaks. */
    @Test
    void aPushThatFailsHalfwayKeepsNeitherTheThingNorTheRow() throws SQLException {
        UUID bad = UUID.randomUUID();
        ObjectNode[] batch = {product(1, "{\"defaultPricePesewas\":1300}"),
                thing("product", bad, T, "{\"name\":\"Bad\",\"defaultPricePesewas\":1}")};
        run("INSERT INTO device (id, name) VALUES ('" + phone + "', 'phone')");
        run("CREATE FUNCTION test_break() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'broken by the test'; END $$");
        try {
            // After the change of the price, before its row.
            run("CREATE TRIGGER test_break BEFORE INSERT ON thing FOR EACH ROW WHEN (NEW.id = '" + bad
                    + "') EXECUTE FUNCTION test_break()");
            fails(batch);
            run("DROP TRIGGER test_break ON thing");
            // After both: the phone's last seen time is the last thing a push writes.
            run("CREATE TRIGGER test_break BEFORE UPDATE ON device FOR EACH ROW WHEN (NEW.id = '" + phone
                    + "') EXECUTE FUNCTION test_break()");
            fails(batch);
        } finally {
            run("DROP FUNCTION test_break() CASCADE");
        }
        push(batch);
        assertEquals(List.of("price item Milo 400g 1200>1300"), rows(), "sent again, it is all there, once");
        assertEquals("1300", storedPrice());
    }

    private void fails(ObjectNode... things) throws SQLException {
        given().auth().oauth2(ownerToken).contentType(ContentType.JSON)
                .body(Fixtures.batch(shop, phone, List.of(), List.of(things)).toString())
                .post("/v1/sync/push").then().statusCode(500);
        assertEquals(List.of(), rows());
        assertEquals("1200", storedPrice());
    }

    private ObjectNode product(long later, String changes) {
        return thing("product", item, T + later, changes);
    }

    private ObjectNode itemPrice(UUID id, long at, UUID product, UUID level, long price) {
        return thing("itemPrice", id, at, "{\"productId\":\"" + product + "\",\"priceLevelId\":\"" + level
                + "\",\"pricePesewas\":" + price + "}");
    }

    /** A change from some phone, which need not be the one of the token, and without an {@code actorId}. */
    private ObjectNode thing(String kind, UUID id, long at, String changes) {
        ObjectNode t = Fixtures.JSON.createObjectNode();
        t.put("id", id.toString()).put("shopId", shop.toString()).put("kind", kind)
                .put("deviceId", "0193a8c0-0000-7000-8000-0000000000d1").put("at", at)
                .set("changes", SalespersonPullTest.json(changes));
        return t;
    }

    private void push(ObjectNode... things) {
        JsonNode r = SalespersonPullTest.push(ownerToken, Fixtures.batch(shop, phone, List.of(), List.of(things)));
        assertEquals(0, r.get("rejected").size(), r.toString());
    }

    private String reason(String token, ObjectNode thing) {
        JsonNode r = SalespersonPullTest.push(token, Fixtures.batch(shop, phone, List.of(), List.of(thing)));
        return r.at("/rejected/0/reason").asText();
    }

    /** The shop's rows in order: kind, thing, name, level, old and new value ({@code -} is null). */
    private List<String> rows() throws SQLException {
        return read("""
                SELECT concat_ws(' ', kind, thing_kind, thing_name, level_name, CASE WHEN kind NOT IN ('deleted', 'restored')
                       THEN COALESCE(old_value::text, '-') || '>' || COALESCE(new_value::text, '-') END)""");
    }

    private List<String> read(String select) throws SQLException {
        String sql = select + " FROM thing_change WHERE shop_id = ?" + (select.contains("DISTINCT") ? "" : " ORDER BY n");
        try (Connection c = database.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, shop);
            List<String> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            return out;
        }
    }

    private String storedPrice() throws SQLException {
        try (Connection c = database.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT data->>'defaultPricePesewas' FROM thing WHERE shop_id = ? AND id = ?")) {
            ps.setObject(1, shop);
            ps.setObject(2, item);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    private void run(String sql) throws SQLException {
        try (Connection c = database.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
