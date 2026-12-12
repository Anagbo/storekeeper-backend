package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Audit S-2: the per-address sign-in limit counts the right-most X-Forwarded-For entry (the one Cloud
 * Run's front end appends), never the left-most one the caller writes; the socket without the header.
 */
@QuarkusTest
class ClientAddressTest {

    static final int PER_IP = 60;

    @Inject
    AgroalDataSource dataSource;

    @BeforeEach
    void freshWindow() {
        // Every bucket counted by earlier tests is out of its window.
        MovableClock.install().advance(Duration.ofDays(1));
    }

    /** The buckets counted a day ahead would otherwise refuse later test classes (the socket one above all). */
    @AfterEach
    void forgetTheBucketsOfThisTest() throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM auth_rate_limit WHERE window_start > ?")) {
            ps.setObject(1, OffsetDateTime.now(ZoneOffset.UTC).plusHours(12));
            ps.executeUpdate();
        }
    }

    static String address() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + r.nextInt(1, 255);
    }

    /** One counted login attempt; the phone is invalid, so only the address is counted and nothing is hashed. */
    static int attempt(String forwardedFor) {
        RequestSpecification req = given().contentType(ContentType.JSON);
        if (forwardedFor != null) {
            req.header("X-Forwarded-For", forwardedFor);
        }
        return req.body(Map.of("phone", "x", "pin", AuthClient.PIN, "deviceId", UUID.randomUUID().toString(),
                "deviceName", "phone")).post("/v1/auth/login").then().extract().statusCode();
    }

    @Test
    void aSpoofedLeftMostEntryDoesNotChangeTheKey() {
        String caller = address();
        for (int i = 0; i < PER_IP; i++) {
            assertEquals(400, attempt(address() + ", " + caller), "attempt " + (i + 1));
        }
        assertEquals(429, attempt(address() + ", " + caller));
        assertEquals(429, attempt(address() + "," + address() + ", " + caller));
    }

    @Test
    void theRightMostEntryIsTheCaller() {
        String caller = address();
        for (int i = 0; i < PER_IP; i++) {
            attempt("203.0.113.7, " + caller);
        }
        assertEquals(429, attempt(caller));
        // The caller's address as a left-most entry is someone else's request.
        assertEquals(400, attempt(caller + ", " + address()));
    }

    @Test
    void twoCallersDoNotShareABucketEvenWithTheSameLeftMostEntry() {
        String spoof = address();
        String a = address();
        for (int i = 0; i < PER_IP; i++) {
            attempt(spoof + ", " + a);
        }
        assertEquals(429, attempt(spoof + ", " + a));
        assertEquals(400, attempt(spoof + ", " + address()));
    }

    @Test
    void withoutTheHeaderTheSocketAddressIsTheKey() {
        for (int i = 0; i < PER_IP; i++) {
            attempt(null);
        }
        assertEquals(429, attempt(null));
        assertEquals(400, attempt(address()));
    }

    // ---- the helper itself

    static ClientAddress helper(int fromRight, boolean log) {
        ClientAddress c = new ClientAddress();
        c.fromRight = fromRight;
        c.logSource = log;
        return c;
    }

    @Test
    void entriesAreCountedFromTheRightOverEveryHeaderLine() {
        ClientAddress last = helper(1, false);
        assertEquals("3.3.3.3", last.key(List.of("1.1.1.1, 2.2.2.2", " 3.3.3.3 "), "9.9.9.9"));
        assertEquals("2.2.2.2", helper(2, false).key(List.of("1.1.1.1, 2.2.2.2", "3.3.3.3"), "9.9.9.9"));
        assertEquals("2.2.2.2", last.key(List.of("1.1.1.1,, 2.2.2.2, "), "9.9.9.9"));
    }

    @Test
    void fewerEntriesOrNoHeaderFallBackToTheSocket() {
        assertEquals("9.9.9.9", helper(1, false).key(List.of(), "9.9.9.9"));
        assertEquals("9.9.9.9", helper(1, false).key(null, "9.9.9.9"));
        assertEquals("9.9.9.9", helper(1, false).key(List.of(" , "), "9.9.9.9"));
        assertEquals("9.9.9.9", helper(2, false).key(List.of("1.1.1.1"), "9.9.9.9"));
        assertEquals("1.1.1.1", helper(0, false).key(List.of("1.1.1.1"), "9.9.9.9"), "below 1 counts as 1");
    }

    @Test
    void theSourceLogIsOffByDefaultAndAtMostOnceAMinuteWithAMaskedKey() {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord r) {
                if (r.getLoggerName() != null && r.getLoggerName().endsWith("ClientAddress")) {
                    lines.add(r instanceof ExtLogRecord e ? e.getFormattedMessage() : r.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
        try {
            helper(1, false).key(List.of("1.2.3.4, 198.51.100.123"), "9.9.9.9");
            assertTrue(lines.isEmpty(), lines.toString());

            ClientAddress logging = helper(1, true);
            logging.key(List.of("1.2.3.4, 198.51.100.123"), "9.9.9.9");
            logging.key(List.of("198.51.100.124"), "9.9.9.9");
            assertEquals(1, lines.size(), lines.toString());
            String line = lines.get(0);
            assertTrue(line.contains("123") && line.contains("from 2 X-Forwarded-For entries"), line);
            assertFalse(line.contains("198.51.100.123") || line.contains("1.2.3.4"), line);
        } finally {
            Logger.getLogger("").removeHandler(capture);
        }
    }
}
