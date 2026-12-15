package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * rules_global.receipt_identity: the server gives each phone of a shop its own letter, A to Z
 * then AA to ZZ (702 phones), returned as {@code shops[].phoneLetter} in every session reply.
 */
@QuarkusTest
class PhoneLetterTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource database;

    static String letter(Map<String, Object> session, UUID shopId) {
        for (Object s : (List<?>) session.get("shops")) {
            Map<?, ?> shop = (Map<?, ?>) s;
            if (shopId.toString().equals(shop.get("id"))) {
                return (String) shop.get("phoneLetter");
            }
        }
        return null;
    }

    static String letter(JsonPath session, UUID shopId) {
        return session.getString("shops.find { it.id == '" + shopId + "' }.phoneLetter");
    }

    JsonPath login(AuthClient.Owner o, UUID deviceId) {
        return client.login(o.phone, AuthClient.PIN, deviceId).statusCode(200).extract().jsonPath();
    }

    UUID device() throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection c = database.getConnection()) {
            Sql.update(c, "INSERT INTO device (id, name, registered_at) VALUES (?, 'phone', ?)", id, Instant.now());
        }
        return id;
    }

    @Test
    void theOwnersFirstPhoneGetsAAndTheNextPhoneB() {
        AuthClient.Owner o = client.newOwner();
        assertEquals("A", letter(o.session, o.shopId), "register-shop");
        assertEquals("B", letter(login(o, UUID.randomUUID()), o.shopId));
    }

    @Test
    void aPhoneKeepsItsLetterOnEveryLaterSignInAndRefresh() {
        AuthClient.Owner o = client.newOwner();
        UUID second = UUID.randomUUID();
        JsonPath b = login(o, second);
        assertEquals("B", letter(b, o.shopId));
        assertEquals("A", letter(login(o, o.deviceId), o.shopId));
        assertEquals("B", letter(login(o, second), o.shopId));
        JsonPath refreshed = client.refresh(b.getString("refreshToken"), second).statusCode(200).extract().jsonPath();
        assertEquals("B", letter(refreshed, o.shopId));
        assertEquals("C", letter(login(o, UUID.randomUUID()), o.shopId));
    }

    @Test
    void aSalespersonsPhoneGetsTheNextLetterInTheirSignInReply() {
        StaffFixture s = StaffFixture.create(client);
        JsonPath again = client.login(s.phone, StaffFixture.NEW_PIN, s.deviceId).statusCode(200).extract().jsonPath();
        assertEquals("salesperson", again.getString("role"));
        assertEquals("B", letter(again, s.owner.shopId));
        JsonPath refreshed = client.refresh(again.getString("refreshToken"), s.deviceId).statusCode(200)
                .extract().jsonPath();
        assertEquals("B", letter(refreshed, s.owner.shopId));
    }

    @Test
    void lettersArePerShop() {
        AuthClient.Owner first = client.newOwner();
        AuthClient.Owner second = client.newOwner();
        assertEquals("A", letter(first.session, first.shopId));
        assertEquals("A", letter(second.session, second.shopId));
        // One phone in two shops of the same owner: its letter in each shop.
        UUID phone = UUID.randomUUID();
        assertEquals("B", letter(login(first, phone), first.shopId));
        UUID added = UUID.randomUUID();
        JsonPath reply = given().header("X-Forwarded-For", client.ip).auth().oauth2(first.access())
                .contentType(ContentType.JSON)
                .body(Map.of("shopId", added.toString(), "shopName", "Kejetia", "country", "GH"))
                .post("/v1/shops").then().statusCode(201).extract().jsonPath();
        assertEquals("A", letter(reply, added), "the owner's phone in the new shop");
        assertEquals("A", letter(reply, first.shopId));
        JsonPath both = login(first, phone);
        assertEquals("B", letter(both, first.shopId));
        assertEquals("B", letter(both, added));
    }

    @Test
    void aRemovedPhonesLetterIsNeverGivenAgain() {
        AuthClient.Owner o = client.newOwner();
        UUID removed = UUID.randomUUID();
        assertEquals("B", letter(login(o, removed), o.shopId));
        given().auth().oauth2(o.access()).post("/v1/devices/{id}/remove", removed).then().statusCode(204);
        assertEquals("C", letter(login(o, UUID.randomUUID()), o.shopId));
    }

    /** Gives the letters at indexes {@code from} to {@code to} (inclusive), but not {@code skip}, to new phones of the shop. */
    void take(UUID shopId, int from, int to, Set<String> skip) throws SQLException {
        try (Connection c = database.getConnection()) {
            c.setAutoCommit(false);
            Instant now = Instant.now();
            for (int i = from; i <= to; i++) {
                String l = PhoneLetters.letterAt(i);
                if (skip.contains(l)) {
                    continue;
                }
                UUID id = UUID.randomUUID();
                Sql.update(c, "INSERT INTO device (id, name, registered_at) VALUES (?, 'phone', ?)", id, now);
                Sql.update(c, "INSERT INTO phone_letter (shop_id, device_id, letter) VALUES (?, ?, ?)",
                        shopId, id, l);
            }
            c.commit();
        }
    }

    @Test
    void the27thPhoneGetsAA() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        take(o.shopId, 1, 25, Set.of());
        assertEquals("AA", letter(login(o, UUID.randomUUID()), o.shopId));
        assertEquals("AB", letter(login(o, UUID.randomUUID()), o.shopId));
        assertEquals("A", letter(login(o, o.deviceId), o.shopId));
    }

    @Test
    void theColumnTakesOneOrTwoUppercaseLettersOnly() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        UUID ok = device();
        try (Connection c = database.getConnection()) {
            Sql.update(c, "INSERT INTO phone_letter (shop_id, device_id, letter) VALUES (?, ?, 'ZZ')", o.shopId, ok);
            for (String bad : List.of("AAA", "a", "Ab", "", "1", "A-")) {
                UUID phone = device();
                SQLException e = assertThrows(SQLException.class, () -> Sql.update(c,
                        "INSERT INTO phone_letter (shop_id, device_id, letter) VALUES (?, ?, ?)", o.shopId, phone, bad),
                        bad);
                assertEquals("23514", e.getSQLState(), bad);
            }
        }
    }

    @Test
    void v19sBackfillStillGivesAToTheOwnersLatestPhone() throws Exception {
        AuthClient.Owner o = client.newOwner();
        UUID latest = UUID.randomUUID();
        login(o, latest);
        String v19;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("db/migration/V19__phone_letter.sql")) {
            v19 = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        int from = v19.indexOf("SELECT DISTINCT ON");
        String backfill = v19.substring(from, v19.indexOf(';', from));
        try (Connection c = database.getConnection()) {
            List<String> rows = Sql.list(c, "SELECT device_id::text || ' ' || letter FROM (" + backfill
                    + ") b (shop_id, device_id, letter) WHERE b.shop_id = ?", rs -> rs.getString(1), o.shopId);
            assertEquals(List.of(latest + " A"), rows);
        }
    }

    @Test
    void the703rdPhoneIsRefusedAndNotKept() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        take(o.shopId, 1, PhoneLetters.MAX_PHONES - 1, Set.of());
        ObjectNode f = AuthContractTest.load("errors/too_many_phones.json");
        ObjectNode req = AuthContractTest.request(f, AuthApi.Login.class);
        UUID refused = UUID.randomUUID();
        req.put("phone", o.phone);
        req.put("pin", AuthClient.PIN);
        req.put("deviceId", refused.toString());
        AuthContractTest.check(f, client.req().body(req.toString()).post("/v1/auth/login"));
        try (Connection c = database.getConnection()) {
            assertNull(Sql.one(c, "SELECT 1 FROM device_user WHERE device_id = ?", rs -> 1, refused),
                    "the refused phone is not kept as signed in");
            assertNull(Sql.one(c, "SELECT 1 FROM phone_letter WHERE device_id = ?", rs -> 1, refused));
        }
        assertEquals("A", letter(login(o, o.deviceId), o.shopId), "a phone with a letter still signs in");
    }

    @Test
    void twoPhonesAskingAtTheSameTimeGetDifferentLetters() throws Exception {
        AuthClient.Owner o = client.newOwner();
        UUID first = device();
        UUID second = device();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection c1 = database.getConnection()) {
            c1.setAutoCommit(false);
            assertEquals("B", PhoneLetters.letter(c1, o.shopId, first, Instant.now()));
            // B is taken but not committed: the second phone also picks B, waits on the key, then takes C.
            Future<String> other = pool.submit(() -> {
                try (Connection c2 = database.getConnection()) {
                    c2.setAutoCommit(false);
                    String l = PhoneLetters.letter(c2, o.shopId, second, Instant.now());
                    c2.commit();
                    return l;
                }
            });
            Thread.sleep(500);
            assertFalse(other.isDone(), "the second phone waits for the first one's B");
            c1.commit();
            assertEquals("C", other.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void twoPhonesAtOnceWhenOnlyAZAndBAAreFreeGetOneEach() throws Exception {
        AuthClient.Owner o = client.newOwner();
        take(o.shopId, 1, PhoneLetters.MAX_PHONES - 1, Set.of("AZ", "BA"));
        List<UUID> phones = List.of(device(), device());
        ExecutorService pool = Executors.newFixedThreadPool(phones.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> letters = new ArrayList<>();
            for (UUID phone : phones) {
                letters.add(pool.submit(() -> {
                    start.await();
                    try (Connection c = database.getConnection()) {
                        return PhoneLetters.letter(c, o.shopId, phone, Instant.now());
                    }
                }));
            }
            start.countDown();
            TreeSet<String> got = new TreeSet<>();
            for (Future<String> l : letters) {
                got.add(l.get(30, TimeUnit.SECONDS));
            }
            assertEquals(new TreeSet<>(List.of("AZ", "BA")), got);
        } finally {
            pool.shutdownNow();
        }
        UUID third = device();
        try (Connection c = database.getConnection()) {
            assertThrows(PhoneLetters.TooManyPhones.class, () -> PhoneLetters.letter(c, o.shopId, third, Instant.now()));
        }
    }

    @Test
    void manyPhonesAtOnceGetDistinctLetters() throws Exception {
        AuthClient.Owner o = client.newOwner();
        List<UUID> phones = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            phones.add(device());
        }
        ExecutorService pool = Executors.newFixedThreadPool(phones.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> letters = new ArrayList<>();
            for (UUID phone : phones) {
                letters.add(pool.submit(() -> {
                    start.await();
                    try (Connection c = database.getConnection()) {
                        return PhoneLetters.letter(c, o.shopId, phone, Instant.now());
                    }
                }));
            }
            start.countDown();
            TreeSet<String> got = new TreeSet<>();
            for (Future<String> l : letters) {
                got.add(l.get(30, TimeUnit.SECONDS));
            }
            assertEquals(new TreeSet<>(List.of("B", "C", "D", "E", "F", "G", "H", "I", "J", "K")), got);
        } finally {
            pool.shutdownNow();
        }
    }
}
