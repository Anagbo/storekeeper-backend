package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/**
 * rules_global.receipt_identity: the server gives every shop a 4-character code, unique across
 * shops and never changed, returned as {@code shops[].shopCode} in every session reply and in
 * POST /v1/shops.
 */
@QuarkusTest
class ShopCodeTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    static String code(JsonPath session, UUID shopId) {
        return session.getString("shops.find { it.id == '" + shopId + "' }.shopCode");
    }

    static String code(Map<String, Object> session, UUID shopId) {
        for (Object s : (List<?>) session.get("shops")) {
            Map<?, ?> shop = (Map<?, ?>) s;
            if (shopId.toString().equals(shop.get("id"))) {
                return (String) shop.get("shopCode");
            }
        }
        return null;
    }

    JsonPath login(AuthClient.Owner o, UUID deviceId) {
        return client.login(o.phone, AuthClient.PIN, deviceId).statusCode(200).extract().jsonPath();
    }

    String stored(UUID shopId) throws SQLException {
        try (Connection c = database.getConnection()) {
            return Sql.one(c, "SELECT code FROM shop WHERE id = ?", rs -> rs.getString(1), shopId);
        }
    }

    /** A shop made before V20: its code taken away by hand. */
    void forget(UUID shopId) throws SQLException {
        try (Connection c = database.getConnection()) {
            Sql.update(c, "UPDATE shop SET code = NULL WHERE id = ?", shopId);
        }
    }

    /** A code no shop holds. */
    String freeCode() throws SQLException {
        SplittableRandom rng = new SplittableRandom();
        try (Connection c = database.getConnection()) {
            while (true) {
                String code = ShopCodes.random(rng);
                if (Sql.one(c, "SELECT 1 FROM shop WHERE code = ?", rs -> 1, code) == null) {
                    return code;
                }
            }
        }
    }

    /** Draws {@code codes} in order, then the last one again and again. */
    static RandomGenerator drawing(String... codes) {
        return new RandomGenerator() {
            int next;

            @Override
            public int nextInt(int bound) {
                assertEquals(ShopCodes.ALPHABET.length(), bound);
                int i = next++;
                String code = codes[Math.min(i / ShopCodes.LENGTH, codes.length - 1)];
                return ShopCodes.ALPHABET.indexOf(code.charAt(i % ShopCodes.LENGTH));
            }

            @Override
            public long nextLong() {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    void aNewShopHasItsCodeInTheRegisterReplyAndKeepsItOnEverySessionReply() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        String code = code(o.session, o.shopId);
        assertNotNull(code);
        assertTrue(code.matches("[A-HJ-NP-Z2-9]{4}"), code);
        assertEquals(code, stored(o.shopId));
        JsonPath again = login(o, UUID.randomUUID());
        assertEquals(code, code(again, o.shopId));
        assertEquals(code, code(client.refresh(o.refresh(), o.deviceId).statusCode(200).extract().jsonPath(), o.shopId));
    }

    @Test
    void anAddedShopGetsItsOwnCodeInPostShops() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        UUID added = UUID.randomUUID();
        JsonPath reply = given().header("X-Forwarded-For", client.ip).auth().oauth2(o.access())
                .contentType(ContentType.JSON)
                .body(Map.of("shopId", added.toString(), "shopName", "Kejetia", "country", "GH"))
                .post("/v1/shops").then().statusCode(201).extract().jsonPath();
        String first = code(reply, o.shopId);
        String second = code(reply, added);
        assertEquals(code(o.session, o.shopId), first);
        assertNotNull(second);
        assertNotEquals(first, second);
        assertEquals(second, stored(added));
        assertEquals(second, code(login(o, o.deviceId), added));
    }

    @Test
    void anOldShopWithoutACodeGetsOneAtItsNextSessionReplyAndKeepsIt() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        forget(o.shopId);
        String code = code(client.refresh(o.refresh(), o.deviceId).statusCode(200).extract().jsonPath(), o.shopId);
        assertNotNull(code);
        assertEquals(code, stored(o.shopId));
        assertEquals(code, code(login(o, UUID.randomUUID()), o.shopId));
        assertEquals(code, code(login(o, o.deviceId), o.shopId));
    }

    @Test
    void aSalespersonGetsTheShopsCode() throws SQLException {
        StaffFixture s = StaffFixture.create(client);
        String code = code(s.owner.session, s.owner.shopId);
        JsonPath session = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200).extract().jsonPath();
        assertEquals("salesperson", session.getString("role"));
        assertEquals(code, code(session, s.owner.shopId));
        JsonPath refreshed = client.refresh(session.getString("refreshToken"), s.deviceId).statusCode(200)
                .extract().jsonPath();
        assertEquals(code, code(refreshed, s.owner.shopId));
        assertEquals(code, stored(s.owner.shopId));
    }

    @Test
    void anOldShopFirstSeenByASalespersonGetsItsCodeThen() throws SQLException {
        StaffFixture s = StaffFixture.create(client);
        forget(s.owner.shopId);
        JsonPath session = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200).extract().jsonPath();
        String code = code(session, s.owner.shopId);
        assertNotNull(code);
        assertEquals(code, code(login(s.owner, s.owner.deviceId), s.owner.shopId));
    }

    @Test
    void ensureKeepsAnExistingCode() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        String code = stored(o.shopId);
        String other = freeCode();
        try (Connection c = database.getConnection()) {
            assertEquals(code, ShopCodes.ensure(c, o.shopId, drawing(other)));
        }
        assertEquals(code, stored(o.shopId));
    }

    @Test
    void aTakenCodeIsDrawnAgainUntilAFreeOneInsideATransaction() throws SQLException {
        AuthClient.Owner holder = client.newOwner();
        AuthClient.Owner o = client.newOwner();
        forget(o.shopId);
        String taken = stored(holder.shopId);
        String free = freeCode();
        try (Connection c = database.getConnection()) {
            c.setAutoCommit(false);
            assertEquals(free, ShopCodes.ensure(c, o.shopId, drawing(taken, taken, free)));
            // The transaction is still usable after the refused updates.
            assertEquals(free, Sql.one(c, "SELECT code FROM shop WHERE id = ?", rs -> rs.getString(1), o.shopId));
            c.commit();
        }
        assertEquals(free, stored(o.shopId));
        assertEquals(taken, stored(holder.shopId), "the other shop keeps its code");
    }

    @Test
    void aTakenCodeIsDrawnAgainWithoutATransaction() throws SQLException {
        AuthClient.Owner holder = client.newOwner();
        AuthClient.Owner o = client.newOwner();
        forget(o.shopId);
        String free = freeCode();
        try (Connection c = database.getConnection()) {
            assertEquals(free, ShopCodes.ensure(c, o.shopId, drawing(stored(holder.shopId), free)));
        }
        assertEquals(free, stored(o.shopId));
    }

    @Test
    void twentyTakenCodesInARowFailCleanly() throws SQLException {
        AuthClient.Owner holder = client.newOwner();
        AuthClient.Owner o = client.newOwner();
        forget(o.shopId);
        String taken = stored(holder.shopId);
        try (Connection c = database.getConnection()) {
            c.setAutoCommit(false);
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> ShopCodes.ensure(c, o.shopId, drawing(taken)));
            assertFalse(e.getMessage().contains(taken), "the code is not in the message");
            assertNull(Sql.one(c, "SELECT code FROM shop WHERE id = ?", rs -> rs.getString(1), o.shopId));
            c.rollback();
        }
        assertNull(stored(o.shopId));
        String free = freeCode();
        try (Connection c = database.getConnection()) {
            // Exactly 20 draws: 19 taken, then a free one, still succeeds.
            String[] draws = new String[ShopCodes.MAX_TRIES];
            java.util.Arrays.fill(draws, taken);
            draws[ShopCodes.MAX_TRIES - 1] = free;
            assertEquals(free, ShopCodes.ensure(c, o.shopId, drawing(draws)));
        }
    }

    @Test
    void theDatabaseRefusesASecondShopWithTheSameCode() throws SQLException {
        AuthClient.Owner first = client.newOwner();
        AuthClient.Owner second = client.newOwner();
        try (Connection c = database.getConnection()) {
            SQLException e = assertThrows(SQLException.class, () -> Sql.update(c,
                    "UPDATE shop SET code = ? WHERE id = ?", stored(first.shopId), second.shopId));
            assertEquals("23505", e.getSQLState());
        }
        assertNotEquals(stored(first.shopId), stored(second.shopId));
    }

    @Test
    void theColumnTakesFourSymbolsOfTheAlphabetOnly() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        forget(o.shopId);
        try (Connection c = database.getConnection()) {
            for (String bad : List.of("ABCI", "ABCO", "AB0C", "AB1C", "abcd", "ABC", "ABCDE", "", "AB-C")) {
                SQLException e = assertThrows(SQLException.class,
                        () -> Sql.update(c, "UPDATE shop SET code = ? WHERE id = ?", bad, o.shopId), bad);
                assertEquals("23514", e.getSQLState(), bad);
            }
        }
        assertNull(stored(o.shopId));
    }

    @Test
    void twoRequestsAtOnceForAShopWithoutACodeEndWithOneCode() throws Exception {
        AuthClient.Owner o = client.newOwner();
        forget(o.shopId);
        String first = freeCode();
        String second;
        do {
            second = freeCode();
        } while (second.equals(first));
        String otherDraw = second;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection c1 = database.getConnection()) {
            c1.setAutoCommit(false);
            assertEquals(first, ShopCodes.ensure(c1, o.shopId, drawing(first)));
            // The shop row is locked until c1 commits: the other request waits, then reads c1's code.
            Future<String> other = pool.submit(() -> {
                try (Connection c2 = database.getConnection()) {
                    c2.setAutoCommit(false);
                    String code = ShopCodes.ensure(c2, o.shopId, drawing(otherDraw));
                    c2.commit();
                    return code;
                }
            });
            Thread.sleep(500);
            assertFalse(other.isDone(), "the second request waits for the first one");
            c1.commit();
            assertEquals(first, other.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(first, stored(o.shopId));
    }

    @Test
    void twoSignInsAtOnceOnAShopWithoutACodeBothGetTheSameCode() throws Exception {
        AuthClient.Owner o = client.newOwner();
        forget(o.shopId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> codes = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                UUID phone = UUID.randomUUID();
                codes.add(pool.submit(() -> {
                    start.await();
                    return code(login(o, phone), o.shopId);
                }));
            }
            start.countDown();
            String a = codes.get(0).get(30, TimeUnit.SECONDS);
            String b = codes.get(1).get(30, TimeUnit.SECONDS);
            assertNotNull(a);
            assertEquals(a, b);
            assertEquals(a, stored(o.shopId));
        } finally {
            pool.shutdownNow();
        }
    }

    /** Pushes one shop-thing change and returns the rejected reasons. */
    List<String> pushShop(String token, UUID shopId, UUID deviceId, Map<String, Object> changes) {
        Map<String, Object> thing = Map.of("id", shopId.toString(), "shopId", shopId.toString(), "kind", "shop",
                "deviceId", deviceId.toString(), "at", System.currentTimeMillis() - 1000, "changes", changes);
        Map<String, Object> batch = Map.of("deviceId", deviceId.toString(), "batchId", UUID.randomUUID().toString(),
                "shopId", shopId.toString(), "events", List.of(), "things", List.of(thing));
        return given().auth().oauth2(token).contentType(ContentType.JSON).body(batch).post("/v1/sync/push")
                .then().statusCode(200).extract().jsonPath().getList("rejected.reason", String.class);
    }

    @Test
    void aShopPushCannotChangeTheCode() throws SQLException {
        StaffFixture s = StaffFixture.create(client);
        AuthClient.Owner o = s.owner;
        String code = stored(o.shopId);
        String other = freeCode();
        // Today a shop thing keeps unknown fields in its synced data; they never reach the shop row.
        assertEquals(List.of(), pushShop(o.access(), o.shopId, o.deviceId,
                Map.of("name", "Ama's Provisions", "shopCode", other, "code", other)));
        assertEquals(List.of("owner_only"), pushShop(s.access, o.shopId, s.deviceId,
                Map.of("shopCode", other, "code", other)));
        assertEquals(code, stored(o.shopId));
        assertEquals(code, code(login(o, o.deviceId), o.shopId));
        JsonPath staff = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200).extract().jsonPath();
        assertEquals(code, code(staff, o.shopId));
    }
}
