package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.storekeeper.api.access.TestTokens;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

@QuarkusTest
class ServerEpochTest {

    @Inject
    AgroalDataSource database;

    @Inject
    Flyway flyway;

    @ConfigProperty(name = "quarkus.datasource.password")
    String databasePassword;

    @Test
    void pullsForDifferentShopsReturnTheSameStoredEpoch() throws SQLException {
        UUID epoch = Fixtures.storedEpoch(database);
        assertEquals(epoch, pullEpoch(UUID.randomUUID()));
        assertEquals(epoch, pullEpoch(UUID.randomUUID()));
    }

    @Test
    void rerunningStartupMigrationsPreservesTheEpoch() {
        UUID shop = UUID.randomUUID();
        UUID before = pullEpoch(shop);
        flyway.migrate();
        assertEquals(before, pullEpoch(shop));
    }

    @Test
    void twoFreshDatabasesGetDifferentEpochs() throws SQLException {
        assertNotEquals(epochFromFreshDatabase(), epochFromFreshDatabase());
    }

    private UUID pullEpoch(UUID shop) {
        String epoch = given().auth().oauth2(TestTokens.owner(shop)).queryParam("shopId", shop.toString())
                .get("/v1/sync/pull").then().statusCode(200).extract().jsonPath().getString("serverEpoch");
        return UUID.fromString(epoch);
    }

    private UUID epochFromFreshDatabase() throws SQLException {
        String name = "epoch_test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = database.getConnection(); Statement admin = c.createStatement()) {
            PGSimpleDataSource fresh = new PGSimpleDataSource();
            fresh.setUrl(c.getMetaData().getURL());
            fresh.setDatabaseName(name);
            fresh.setUser(c.getMetaData().getUserName());
            fresh.setPassword(databasePassword);
            admin.execute("CREATE DATABASE " + name + " TEMPLATE template0");
            try {
                Flyway.configure().dataSource(fresh).load().migrate();
                return Fixtures.storedEpoch(fresh);
            } finally {
                admin.execute("DROP DATABASE " + name);
            }
        }
    }
}
