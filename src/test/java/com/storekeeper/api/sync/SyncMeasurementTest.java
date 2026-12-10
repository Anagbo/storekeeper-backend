package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.http.ContentType;
import io.vertx.core.json.JsonObject;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(SyncMeasurementTest.Compressed.class)
class SyncMeasurementTest {
    public static class Compressed implements QuarkusTestProfile {
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.http.enable-compression", "true");
        }
    }

    @TestHTTPResource
    URI base;
    final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
    final Logger logger = Logger.getLogger(SyncMeasurement.CATEGORY);
    final Handler capture = new Handler() {
        public void publish(LogRecord record) { lines.add(record.getMessage()); }
        public void flush() {}
        public void close() {}
    };

    @BeforeEach
    void listen() { logger.addHandler(capture); }

    @AfterEach
    void stop() { logger.removeHandler(capture); }

    @Test
    void measuresPushRestoreAndPullWithoutSensitiveValues() throws InterruptedException {
        UUID shop = UUID.randomUUID();
        String bearer = TestTokens.owner(shop);
        ObjectNode item = Fixtures.record("things/product.json", shop);
        ObjectNode batch = Fixtures.batch(shop, UUID.randomUUID(), List.of(), List.of(item));
        batch.put("name", "Sample Person").put("phone", "5550100099").put("PIN", "012345");
        for (boolean restore : List.of(false, true)) {
            byte[] body = batch.put("restore", restore).toString().getBytes(StandardCharsets.UTF_8);
            int bytesOut = given().auth().oauth2(bearer).contentType(ContentType.JSON).body(body)
                    .post("/v1/sync/push").then().statusCode(200).extract().asByteArray().length;
            check("push", shop, 1, 1, body.length, bytesOut, restore, 200, bearer);
        }
        int bytesOut = given().auth().oauth2(bearer).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().asByteArray().length;
        check("pull", shop, 0, 1, 0, bytesOut, false, 200, bearer);
        assertTrue(lines.isEmpty());
    }

    @Test
    void measuresJsonBytesWhenHttp2QueuesACompressedResponse() throws Exception {
        UUID shop = UUID.randomUUID();
        String bearer = TestTokens.owner(shop);
        HttpRequest req = HttpRequest.newBuilder(base.resolve("/v1/sync/pull?shopId=" + shop))
                .header("Authorization", "Bearer " + bearer).header("Accept-Encoding", "gzip").build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(HttpClient.Version.HTTP_2, response.version());
            assertEquals(200, response.statusCode());
            assertEquals("gzip", response.headers().firstValue("Content-Encoding").orElse(""));
            try (var gzip = new GZIPInputStream(new ByteArrayInputStream(response.body()))) {
                check("pull", shop, 0, 0, 0, gzip.readAllBytes().length, false, 200, bearer);
            }
        }
    }

    @Test
    void measuresUnauthenticatedCallWithoutTrustingTheShopParameter() throws InterruptedException {
        int bytesOut = given().queryParam("shopId", UUID.randomUUID().toString())
                .get("/v1/sync/pull").then().statusCode(401).extract().asByteArray().length;
        check("pull", null, 0, 0, 0, bytesOut, false, 401, "untrusted");
        assertTrue(lines.isEmpty());
    }

    private void check(String endpoint, UUID shop, int in, int out, int requestBytes, int responseBytes,
            boolean restore, int status, String bearer) throws InterruptedException {
        String line = lines.poll(3, TimeUnit.SECONDS);
        assertNotNull(line, "missing sync measurement");
        for (String secret : List.of(bearer, "Sample Person", "5550100099", "012345", "token", "PIN", "phone", "name")) {
            assertFalse(line.contains(secret), "unexpected sensitive field or value");
        }
        JsonObject json = new JsonObject(line);
        assertEquals(Set.of("event", "endpoint", "shopId", "recordsIn", "recordsOut", "requestBytes",
                "responseBytes", "milliseconds", "restore", "status"), json.fieldNames());
        assertEquals("sync_call", json.getString("event"));
        assertEquals("/v1/sync/" + endpoint, json.getString("endpoint"));
        assertEquals(shop == null ? null : shop.toString(), json.getString("shopId"));
        assertEquals(in, json.getInteger("recordsIn"));
        assertEquals(out, json.getInteger("recordsOut"));
        assertEquals(requestBytes, json.getInteger("requestBytes"));
        assertEquals(responseBytes, json.getInteger("responseBytes"));
        assertTrue(json.getLong("milliseconds") >= 0);
        assertEquals(restore, json.getBoolean("restore"));
        assertEquals(status, json.getInteger("status"));
    }
}
