package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The owner's restore push ({@code "restore": true}, contract/batches/restore-push.json): records of
 * other actors, strangers as {@code soldBy} and costs on a reset plan are accepted, actorIds are kept,
 * repeats are idempotent, conflicts are refused, only the owner may do it, and each call writes one
 * auth_audit row with counts only.
 */
@QuarkusTest
class RestorePushTest {

    static final String FIXTURE = "batches/restore-push.json";
    static final String FIXTURE_SHOP = "0193a8c0-0000-7000-8000-0000000000a1";
    static final String SALE = "0193a8c0-0000-7000-8000-000000000701";
    static final String STOCK = "0193a8c0-0000-7000-8000-000000000702";
    static final String PRODUCT = "0193a8c0-0000-7000-8000-000000000703";
    static final String C2 = "0193a8c0-0000-7000-8000-0000000000c2";
    static final String C5 = "0193a8c0-0000-7000-8000-0000000000c5";
    static final String C6 = "0193a8c0-0000-7000-8000-0000000000c6";

    @Inject
    AgroalDataSource dataSource;

    /** A wiped server's shop: registered again by its owner, who is back on the free plan (no set_costs). */
    final class Shop {
        final UUID id = UUID.randomUUID();
        final UUID owner = UUID.randomUUID();
        final UUID ownerDevice = UUID.randomUUID();
        final String sale = UUID.randomUUID().toString();
        final String stock = UUID.randomUUID().toString();
        final String product = UUID.randomUUID().toString();

        Shop() {
            TestTokens.token(owner, Role.OWNER, id);
            TestPlans.put(owner, "free");
        }

        String ownerToken(UUID device) {
            return AccessTokens.signToken(owner, Role.OWNER, List.of(id), device).token();
        }

        /** The fixture batch moved into this shop, with this shop's record ids. */
        ObjectNode batch(UUID device) {
            String text = Fixtures.load(FIXTURE).toString()
                    .replace(FIXTURE_SHOP, id.toString())
                    .replace(SALE, sale).replace(STOCK, stock).replace(PRODUCT, product);
            ObjectNode b = read(text);
            b.put("deviceId", device.toString());
            b.put("batchId", UUID.randomUUID().toString());
            return b;
        }

        ValidatableResponse push(String token, ObjectNode batch) {
            return given().auth().oauth2(token).contentType(ContentType.JSON).body(batch.toString())
                    .post("/v1/sync/push").then();
        }

        JsonNode restore(UUID device) {
            return read(push(ownerToken(device), batch(device)).statusCode(200).extract().asString());
        }

        JsonNode pull() {
            return read(given().auth().oauth2(ownerToken(ownerDevice))
                    .get("/v1/sync/pull?shopId=" + id + "&since=0").then().statusCode(200).extract().asString());
        }
    }

    // ---- accepted

    @Test
    void anOwnerRestoreAcceptsOtherActorsStrangersAndCostsOnAResetPlan() {
        Shop s = new Shop();
        JsonNode res = s.restore(s.ownerDevice);
        assertEquals(List.of(), reasons(res), res.toString());
        assertEquals(3, res.get("acceptedIds").size());

        JsonNode pulled = s.pull();
        JsonNode sale = byId(pulled.get("events"), s.sale);
        assertEquals(C2, sale.get("actorId").asText(), "actorId is kept, not rewritten to the owner");
        assertEquals(C6, sale.get("soldBy").asText());
        JsonNode stock = byId(pulled.get("events"), s.stock);
        assertEquals(C5, stock.get("actorId").asText());
        assertEquals(900, stock.at("/payload/unitCostPesewas").asInt());
        assertEquals(900, byId(pulled.get("things"), s.product).at("/data/cost_price_pesewas").asInt());
    }

    @Test
    void aRestoreFlagThatIsNotABooleanIs400() {
        Shop s = new Shop();
        ObjectNode b = s.batch(s.ownerDevice);
        b.put("restore", "yes");
        s.push(s.ownerToken(s.ownerDevice), b).statusCode(400);
        assertEquals(0, storedRecords(s));
    }

    // ---- refused

    @Test
    void aSalespersonARemovedStaffARevokedDeviceAndNoTokenAreRefusedAndNothingIsStored() throws SQLException {
        Shop s = new Shop();

        String staff = TestTokens.token(UUID.randomUUID(), Role.SALESPERSON, s.id);
        s.push(staff, s.batch(s.ownerDevice)).statusCode(403).body("error", org.hamcrest.Matchers.is("owner_only"));

        UUID removed = UUID.randomUUID();
        String removedToken = TestTokens.token(removed, Role.SALESPERSON, s.id);
        sql("DELETE FROM membership WHERE user_id = ?", removed);
        sql("INSERT INTO staff_removal (user_id, shop_id, removed_at) VALUES (?, ?, now())", removed, s.id);
        s.push(removedToken, s.batch(s.ownerDevice)).statusCode(403)
                .body("error", org.hamcrest.Matchers.is("removed_from_shop"));

        UUID revoked = UUID.randomUUID();
        sql("INSERT INTO device (id, name, revoked_at) VALUES (?, 'Old phone', now())", revoked);
        s.push(s.ownerToken(revoked), s.batch(revoked)).statusCode(403)
                .body("error", org.hamcrest.Matchers.is("device_revoked"));

        given().contentType(ContentType.JSON).body(s.batch(s.ownerDevice).toString())
                .post("/v1/sync/push").then().statusCode(401);

        assertEquals(0, storedRecords(s));
        assertEquals(List.of(), auditRows(s.id), "no audit row for a refused call");
    }

    // ---- idempotent, conflicts

    @Test
    void theSameRestoreTwiceAndFromTwoPhonesStoresEachIdOnce() {
        Shop s = new Shop();
        UUID otherPhone = UUID.randomUUID();
        for (UUID device : List.of(s.ownerDevice, s.ownerDevice, otherPhone)) {
            JsonNode res = s.restore(device);
            assertEquals(List.of(), reasons(res), res.toString());
            assertEquals(3, res.get("acceptedIds").size());
        }
        assertEquals(3, storedRecords(s));

        JsonNode pulled = s.pull();
        List<String> ids = new ArrayList<>(pulled.get("events").findValuesAsText("id"));
        ids.addAll(pulled.get("things").findValuesAsText("id"));
        assertEquals(3, ids.size(), pulled.toString());
        assertEquals(java.util.Set.of(s.sale, s.stock, s.product), java.util.Set.copyOf(ids));
        long last = 0;
        for (JsonNode e : pulled.get("events")) {
            assertTrue(e.get("seq").asLong() > last, "pull is in seq order");
            last = e.get("seq").asLong();
        }
    }

    @Test
    void theSameIdWithDifferentContentIsAConflictAndTheOriginalIsKept() {
        Shop s = new Shop();
        s.restore(s.ownerDevice);

        ObjectNode changed = s.batch(s.ownerDevice);
        ((ObjectNode) changed.get("events").get(0).get("payload")).put("amountPesewas", 9999);
        JsonNode res = read(s.push(s.ownerToken(s.ownerDevice), changed).statusCode(200).extract().asString());
        assertEquals(List.of(Map.of("id", s.sale, "reason", "conflict")), rejected(res));

        JsonNode sale = byId(s.pull().get("events"), s.sale);
        assertEquals(1200, sale.at("/payload/amountPesewas").asInt());
    }

    // ---- a normal push is unchanged

    @Test
    void aNormalPushStillRefusesForeignActorsStrangersAndCostsOutsideThePlan() {
        Shop s = new Shop();
        String token = s.ownerToken(s.ownerDevice);

        ObjectNode asIs = s.batch(s.ownerDevice);
        asIs.remove("restore");
        JsonNode res = read(s.push(token, asIs).statusCode(200).extract().asString());
        assertEquals(List.of("invalid_actor", "invalid_actor", "invalid_actor"), reasons(res));

        ObjectNode mine = s.batch(s.ownerDevice);
        mine.put("restore", false);
        for (JsonNode e : mine.get("events")) {
            ((ObjectNode) e).put("actorId", s.owner.toString());
        }
        ((ObjectNode) mine.get("things").get(0)).put("actorId", s.owner.toString());
        res = read(s.push(token, mine).statusCode(200).extract().asString());
        assertEquals(List.of(Map.of("id", s.sale, "reason", "invalid_soldBy"),
                Map.of("id", s.stock, "reason", "not_in_plan"),
                Map.of("id", s.product, "reason", "not_in_plan")), rejected(res));

        assertEquals(0, storedRecords(s));
        assertEquals(List.of(), auditRows(s.id), "a normal push writes no audit row");
    }

    // ---- audit

    @Test
    void eachRestoreCallWritesOneAuditRowWithCountsOnly() throws SQLException {
        Shop s = new Shop();
        s.restore(s.ownerDevice);
        ObjectNode changed = s.batch(s.ownerDevice);
        ((ObjectNode) changed.get("events").get(0).get("payload")).put("amountPesewas", 9999);
        s.push(s.ownerToken(s.ownerDevice), changed).statusCode(200);

        List<List<String>> rows = auditRows(s.id);
        assertEquals(2, rows.size(), rows.toString());
        for (List<String> row : rows) {
            assertEquals(s.owner.toString(), row.get(2));
            assertEquals(s.ownerDevice.toString(), row.get(3));
            assertEquals("OWNER_RESTORE_PUSH", row.get(4));
            String all = String.join("|", row);
            for (String content : List.of(s.sale, s.stock, s.product, C2, C5, C6, "Milo", "sale", "stockEvent")) {
                assertFalse(all.contains(content), "audit row holds record content: " + content);
            }
        }
        assertEquals(List.of(List.of("3", "3", "0"), List.of("3", "2", "1")),
                rows.stream().map(r -> r.subList(6, 9)).toList());

        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                SELECT column_name FROM information_schema.columns
                WHERE table_name = 'auth_audit' ORDER BY ordinal_position""");
                ResultSet rs = ps.executeQuery()) {
            List<String> columns = new ArrayList<>();
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
            assertEquals(List.of("id", "shop_id", "user_id", "device_id", "event_type", "at",
                    "received_count", "accepted_count", "refused_count"), columns);
        }
    }

    // ---- helpers

    static List<String> reasons(JsonNode res) {
        return res.get("rejected").findValuesAsText("reason");
    }

    static List<Map<String, String>> rejected(JsonNode res) {
        List<Map<String, String>> out = new ArrayList<>();
        for (JsonNode r : res.get("rejected")) {
            out.add(Map.of("id", r.get("id").asText(), "reason", r.get("reason").asText()));
        }
        return out;
    }

    static JsonNode byId(JsonNode list, String id) {
        for (JsonNode n : list) {
            if (n.get("id").asText().equals(id)) {
                return n;
            }
        }
        throw new AssertionError("no " + id + " in " + list);
    }

    static ObjectNode read(String text) {
        try {
            return (ObjectNode) Fixtures.JSON.readTree(text);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Events and things stored for the shop. */
    long storedRecords(Shop s) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                SELECT (SELECT count(*) FROM event WHERE shop_id = ?) + (SELECT count(*) FROM thing WHERE shop_id = ?)""")) {
            ps.setObject(1, s.id);
            ps.setObject(2, s.id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every column of the shop's audit rows, as text, oldest first. */
    List<List<String>> auditRows(UUID shopId) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                SELECT id::text, shop_id::text, user_id::text, device_id::text, event_type, at::text,
                       received_count::text, accepted_count::text, refused_count::text
                FROM auth_audit WHERE shop_id = ? ORDER BY at, received_count, accepted_count DESC""")) {
            ps.setObject(1, shopId);
            List<List<String>> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<String> row = new ArrayList<>();
                    for (int i = 1; i <= 9; i++) {
                        row.add(rs.getString(i));
                    }
                    out.add(row);
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    void sql(String sql, Object... params) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
