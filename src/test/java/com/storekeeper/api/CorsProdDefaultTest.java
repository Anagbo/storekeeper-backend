package com.storekeeper.api;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * With the production default (CORS_ORIGINS unset) no cross-origin call is allowed. The app
 * runs in the test profile with the origins cleared, as prod leaves them.
 */
@QuarkusTest
@TestProfile(CorsProdDefaultTest.NoOrigins.class)
class CorsProdDefaultTest {

    public static class NoOrigins implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.http.cors.origins", "");
        }
    }

    @Test
    void prodDefaultsToNoOrigins() throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(Path.of("src/main/resources/application.properties"))) {
            p.load(in);
        }
        assertEquals("${CORS_ORIGINS:}", p.getProperty("%prod.quarkus.http.cors.origins"));
        assertEquals("true", p.getProperty("quarkus.http.cors.enabled"));
    }

    @Test
    void noOriginIsAllowed() {
        CorsTest.preflight(CorsTest.APP).statusCode(403)
                .header("Access-Control-Allow-Origin", nullValue());
    }
}
