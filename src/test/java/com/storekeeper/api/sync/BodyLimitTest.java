package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

/**
 * Audit S-11: the production body limit (read from application-prod.properties, so the file and the
 * test cannot drift) stops big bodies before they are read whole, and lets every allowed batch through.
 */
@QuarkusTest
@TestProfile(BodyLimitTest.ProdLimit.class)
class BodyLimitTest {

    static String prodLimit() {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(Path.of("src/main/resources/application-prod.properties"))) {
            p.load(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return p.getProperty("quarkus.http.limits.max-body-size");
    }

    public static class ProdLimit implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.http.limits.max-body-size", prodLimit());
        }
    }

    final UUID shop = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final String token = TestTokens.owner(shop);

    @Test
    void theProdFileSetsThreeHundredKilobytes() {
        assertEquals("300K", prodLimit());
    }

    /** A valid batch of one reminder whose note pads the body to exactly {@code bytes} bytes. */
    byte[] batchOf(int bytes) {
        ObjectNode e = Fixtures.record("events/reminder.json", shop);
        ObjectNode payload = (ObjectNode) e.get("payload");
        payload.put("note", "");
        int base = Fixtures.batch(shop, device, List.of(e), List.of()).toString().getBytes(StandardCharsets.UTF_8).length;
        payload.put("note", "x".repeat(bytes - base));
        byte[] body = Fixtures.batch(shop, device, List.of(e), List.of()).toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(bytes, body.length);
        return body;
    }

    Response push(byte[] body, boolean gzip) throws IOException {
        var spec = given().auth().oauth2(token).contentType(ContentType.JSON);
        if (gzip) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream z = new GZIPOutputStream(out)) {
                z.write(body);
            }
            spec = spec.header("Content-Encoding", "gzip");
            body = out.toByteArray();
        }
        return spec.body(body).post("/v1/sync/push");
    }

    @Test
    void aBatchOf240And256KilobytesGoesThrough() throws IOException {
        assertEquals(200, push(batchOf(240 * 1024), false).statusCode());
        Response r = push(batchOf(256 * 1024), false);
        assertEquals(200, r.statusCode(), r.asString());
        assertEquals(0, r.jsonPath().getList("rejected").size());
    }

    @Test
    void aGzippedBatchOf256KilobytesGoesThrough() throws IOException {
        Response r = push(batchOf(256 * 1024), true);
        assertEquals(200, r.statusCode(), r.asString());
    }

    @Test
    void aBodyJustOver256KilobytesIsTheBatchTooLargeAnswer() throws IOException {
        Response r = push(batchOf(256 * 1024 + 1), false);
        assertEquals(413, r.statusCode());
        assertEquals("batch_too_large", r.jsonPath().getString("error"));
    }

    @Test
    void aBodyOverTheLimitIsRefusedWith413() throws IOException {
        // The server may close the connection before the sender has finished writing a body this
        // far over the limit, which the client sees as a reset instead of the 413. Either way it is
        // refused without being read whole, and nothing is stored.
        byte[] huge = "{\"x\":\"".concat("y".repeat(5 * 1024 * 1024)).concat("\"}").getBytes(StandardCharsets.UTF_8);
        for (byte[] body : List.of(batchOf(301 * 1024), batchOf(400 * 1024), huge)) {
            try {
                assertEquals(413, push(body, false).statusCode());
            } catch (java.net.SocketException closed) {
                // the connection was closed on the sender
            }
        }
        assertEquals(0, given().auth().oauth2(token).queryParam("shopId", shop.toString()).get("/v1/sync/pull")
                .jsonPath().getList("events").size());
    }

    @Test
    void theLimitCountsTheSizeAfterDecompression() throws IOException {
        // Small on the wire (a few KB), 3 MB once inflated: refused all the same.
        byte[] inflated = "{\"x\":\"".concat("y".repeat(3 * 1024 * 1024)).concat("\"}").getBytes(StandardCharsets.UTF_8);
        assertEquals(413, push(inflated, true).statusCode());
        // Nothing of it was stored.
        assertEquals(0, given().auth().oauth2(token).queryParam("shopId", shop.toString()).get("/v1/sync/pull")
                .jsonPath().getList("events").size());
    }
}
