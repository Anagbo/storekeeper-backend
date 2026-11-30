package com.storekeeper.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/** CORS in the test profile, which allows the dev server origin like dev does. */
@QuarkusTest
class CorsTest {

    static final String APP = "http://localhost:5173";

    static io.restassured.response.ValidatableResponse preflight(String origin) {
        return given()
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization,content-type,content-encoding")
                .options("/v1/sync/push")
                .then();
    }

    @Test
    void aPreflightFromTheAppOriginSucceeds() {
        preflight(APP).statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(APP))
                .header("Access-Control-Allow-Methods", containsString("POST"))
                .header("Access-Control-Allow-Headers", containsString("Authorization"))
                .header("Access-Control-Allow-Headers", containsString("Content-Encoding"))
                .header("Access-Control-Allow-Credentials", not(equalTo("true")))
                .header("Access-Control-Expose-Headers", nullValue());
    }

    @Test
    void aPreflightFromAnotherOriginIsRefused() {
        preflight("http://evil.example").statusCode(403)
                .header("Access-Control-Allow-Origin", nullValue());
    }

    @Test
    void aPreflightForAMethodNotAllowedIsRefused() {
        given().header("Origin", APP).header("Access-Control-Request-Method", "DELETE")
                .options("/v1/sync/push")
                .then().header("Access-Control-Allow-Methods", not(containsString("DELETE")));
    }
}
