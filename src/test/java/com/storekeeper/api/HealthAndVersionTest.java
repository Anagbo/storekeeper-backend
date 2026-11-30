package com.storekeeper.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.startsWith;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
class HealthAndVersionTest {

    @Test
    void livenessIsUp() {
        given().when().get("/healthz/live")
                .then().statusCode(200).body("status", equalTo("UP"));
    }

    @Test
    void readinessIsUpAndIncludesTheDatabase() {
        given().when().get("/healthz/ready")
                .then().statusCode(200)
                .body("status", equalTo("UP"))
                .body("checks.name", hasItem("Database connections health check"));
    }

    @Test
    void healthzIsUp() {
        given().when().get("/healthz")
                .then().statusCode(200).body("status", equalTo("UP"));
    }

    @Test
    void versionReturnsAppAndQuarkusVersions() {
        given().when().get("/v1/version")
                .then().statusCode(200)
                .body("app", not(emptyOrNullString()))
                .body("quarkus", startsWith("3.40."));
    }
}
