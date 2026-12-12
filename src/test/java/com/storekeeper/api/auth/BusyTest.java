package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.storekeeper.api.Busy;
import com.storekeeper.api.access.TestTokens;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;

/**
 * Audit S-3: a push waits for no other push of its shop (503 busy at once), the shop lock is the
 * shop's own row (no shared key), and a flood of sign-ins cannot take the pool from sync. With the
 * production pool size and the documented lock and statement timeouts.
 */
@QuarkusTest
@TestProfile(BusyTest.SmallPool.class)
class BusyTest {

    public static class SmallPool implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "quarkus.datasource.jdbc.max-size", "3",
                    "quarkus.datasource.jdbc.acquisition-timeout", "PT1S",
                    // The same startup options docs/deploy/env.md puts in the JDBC URL.
                    "quarkus.datasource.jdbc.additional-jdbc-properties.options",
                    "-c lock_timeout=4s -c statement_timeout=8s",
                    "auth.hash.concurrency", "2",
                    "auth.hash.wait", "PT2S");
        }
    }

    @Inject
    AgroalDataSource dataSource;

    final UUID device = UUID.randomUUID();

    String push(UUID shop) {
        UUID id = UUID.randomUUID();
        return """
                {"deviceId":"%s","batchId":"%s","shopId":"%s","things":[],"events":[
                 {"id":"%s","shopId":"%s","deviceId":"%s","actorId":"%s","type":"payment","v":1,
                  "createdAt":1796025600000,"payload":{"amountPesewas":500}}]}"""
                .formatted(device, UUID.randomUUID(), shop, id, shop, device, TestTokens.OWNER);
    }

    static Response post(String token, String body) {
        return given().auth().oauth2(token).contentType(ContentType.JSON).body(body).post("/v1/sync/push");
    }

    static Response pull(String token, UUID shop) {
        return given().auth().oauth2(token).queryParam("shopId", shop.toString()).get("/v1/sync/pull");
    }

    /** What a running push of the shop holds, from a connection of the app's own pool. */
    Connection holdShop(UUID shop) throws SQLException {
        Connection c = dataSource.getConnection();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shop WHERE id = ? FOR NO KEY UPDATE")) {
            ps.setObject(1, shop);
            ps.executeQuery().close();
        }
        return c;
    }

    static void release(Connection c) throws SQLException {
        c.rollback();
        c.close();
    }

    /** The first push and pull of a fresh app are slow for reasons of their own; the timed tests come after one. */
    void warmUp() {
        UUID shop = UUID.randomUUID();
        String token = TestTokens.owner(shop);
        post(token, push(shop)).then().statusCode(200);
        pull(token, shop).then().statusCode(200);
    }

    /** Status, Retry-After and body as in contract/auth/errors/busy.json. */
    static void assertBusy(Response r) {
        JsonNode f;
        try (InputStream in = BusyTest.class.getClassLoader().getResourceAsStream("contract/auth/errors/busy.json")) {
            f = new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertEquals(f.get("status").asInt(), r.statusCode(), r.asString());
        assertEquals(f.get("responseHeaders").get("Retry-After").asText(), r.header("Retry-After"));
        assertEquals(f.get("response"), r.as(JsonNode.class));
    }

    @Test
    void aSecondPushOfTheSameShopIsAnsweredBusyAtOnceAndThePoolStillServes() throws SQLException {
        warmUp();
        UUID shop = UUID.randomUUID();
        String token = TestTokens.owner(shop);
        String body = push(shop);
        Connection running = holdShop(shop);
        try {
            long start = System.nanoTime();
            Response r = post(token, body);
            long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertBusy(r);
            assertTrue(ms < 1000, "answered after " + ms + " ms");
            // The refused push gave its connection back: two of three are free for anyone.
            pull(token, shop).then().statusCode(200);
            pull(TestTokens.owner(UUID.randomUUID()), UUID.randomUUID()).then().statusCode(403);
        } finally {
            release(running);
        }
        // Nothing of the refused batch was kept; the same batch goes in once the shop is free.
        post(token, body).then().statusCode(200).body("rejected.size()", org.hamcrest.Matchers.is(0));
    }

    @Test
    void anotherShopIsNotHeldUpEvenWithTheKeyTheOldLockWouldHaveShared() throws SQLException {
        UUID a = UUID.randomUUID();
        // The old advisory lock key was msb ^ lsb: this shop had the same key as shop a.
        long flip = 0x00000000FFFF0000L;
        UUID b = new UUID(a.getMostSignificantBits() ^ flip, a.getLeastSignificantBits() ^ flip);
        assertEquals(a.getMostSignificantBits() ^ a.getLeastSignificantBits(),
                b.getMostSignificantBits() ^ b.getLeastSignificantBits());
        String tokenB = TestTokens.owner(b);
        TestTokens.owner(a);
        Connection running = holdShop(a);
        try {
            // Held up by shop a's lock, it would be answered 503 busy (NOWAIT).
            post(tokenB, push(b)).then().statusCode(200);
        } finally {
            release(running);
        }
    }

    @Test
    void aPushForAShopWithNoRowIsStill404() {
        UUID shop = UUID.randomUUID();
        String token = TestTokens.unregistered(UUID.randomUUID(), com.storekeeper.api.access.Role.OWNER, shop);
        post(token, push(shop)).then().statusCode(404).body("error", org.hamcrest.Matchers.equalTo("shop_not_registered"));
    }

    @Test
    void aFloodOfSignInsDoesNotStarveSync() throws Exception {
        warmUp();
        UUID shop = UUID.randomUUID();
        String token = TestTokens.owner(shop);
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            List<Future<Response>> logins = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                // Unknown numbers from different addresses: each costs one PIN hash, none is rate limited.
                String phone = "+23320" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
                String ip = "10.9." + i + "." + ThreadLocalRandom.current().nextInt(1, 255);
                logins.add(pool.submit(() -> given().contentType(ContentType.JSON).header("X-Forwarded-For", ip)
                        .body(Map.of("phone", phone, "pin", AuthClient.PIN, "deviceId", UUID.randomUUID().toString(),
                                "deviceName", "phone"))
                        .post("/v1/auth/login")));
            }
            Thread.sleep(300); // the hashes are under way
            long start = System.nanoTime();
            pull(token, shop).then().statusCode(200);
            post(token, push(shop)).then().statusCode(200);
            long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(ms < 1500, "sync took " + ms + " ms during the flood");
            for (Future<Response> f : logins) {
                Response r = f.get();
                if (r.statusCode() == 503) {
                    assertBusy(r);
                } else {
                    assertEquals(401, r.statusCode(), r.asString());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theDocumentedTimeoutsReachTheConnection() throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            assertEquals("4s", show(c, "lock_timeout"));
            assertEquals("8s", show(c, "statement_timeout"));
        }
    }

    static String show(Connection c, String setting) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SHOW " + setting); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }

    // ---- the gate itself

    static HashGate gate(int concurrency, Duration wait) {
        HashGate g = new HashGate();
        g.concurrency = concurrency;
        g.wait = wait;
        g.metrics = new SimpleMeterRegistry();
        g.init();
        return g;
    }

    @Test
    void theGateLetsAtMostItsCountInAndAnswersBusyAfterTheWait() {
        HashGate g = gate(2, Duration.ofMillis(200));
        HashGate.Permit one = g.enter();
        HashGate.Permit two = g.enter();
        long start = System.nanoTime();
        Busy busy = assertThrows(Busy.class, g::enter);
        long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
        assertTrue(ms >= 150 && ms < 1500, "refused after " + ms + " ms");
        assertEquals(503, busy.getResponse().getStatus());
        assertEquals("2", busy.getResponse().getHeaderString("Retry-After"));
        assertEquals(Map.of("error", "busy"), busy.getResponse().getEntity());
        one.close();
        g.enter().close();
        two.close();
        assertEquals(1.0, g.metrics.counter("auth.hash.busy").count());
    }
}
