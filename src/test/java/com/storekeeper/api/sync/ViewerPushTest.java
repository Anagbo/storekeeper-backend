package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import com.storekeeper.api.access.ViewOnly;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A viewer's push is refused as a whole and stores nothing: by the request filter, and by push itself. */
@QuarkusTest
class ViewerPushTest {

    final UUID shop = UUID.randomUUID();
    final UUID viewer = UUID.randomUUID();

    @Inject
    AgroalDataSource database;

    @Test
    void theWholePushIsRefusedAndNothingIsStored() throws SQLException {
        refusedInEveryForm();
    }

    /** The filter is replaced by one that lets everything through, so only the check in push is left. */
    @Test
    void pushRefusesByItselfWhenTheFilterLetsItThrough() throws SQLException {
        QuarkusMock.installMockForType(new ViewOnly() {
            @Override
            public Response refuseChanges(ContainerRequestContext request) {
                return null;
            }
        }, ViewOnly.class);
        // The filter is really out: the endpoint's own answer, not view_only.
        given().auth().oauth2(TestTokens.token(viewer, Role.VIEWER, shop)).contentType(ContentType.JSON).body("{}")
                .post("/v1/shops").then().statusCode(403).body("error", equalTo("forbidden"));
        refusedInEveryForm();
    }

    private void refusedInEveryForm() throws SQLException {
        String token = TestTokens.token(viewer, Role.VIEWER, shop);
        ObjectNode all = batch(viewer);
        push(token, all).statusCode(403).body("error", equalTo("view_only")).body("size()", equalTo(1));
        push(token, all.deepCopy().put("restore", true)).statusCode(403).body("error", equalTo("view_only"));
        ObjectNode reminder = Fixtures.batch(shop, UUID.randomUUID(), List.of(record("reminder", viewer)), List.of());
        push(token, reminder).statusCode(403).body("error", equalTo("view_only"));
        assertEquals(0, stored(), "nothing of any of them");

        // The same records are good ones: from the owner the sale, the reminder and the customer are kept.
        UUID owner = UUID.randomUUID();
        push(TestTokens.token(owner, Role.OWNER, shop), batch(owner)).statusCode(200)
                .body("acceptedIds", hasSize(3)).body("rejected.reason", equalTo(List.of("unknown_type")));
        assertEquals(3, stored());
    }

    /** A sale, a reminder, an event type the server does not know, and a new customer. */
    private ObjectNode batch(UUID actor) {
        return Fixtures.batch(shop, UUID.randomUUID(), List.of(record("transaction", actor), record("reminder", actor),
                record("reminder", actor).put("type", "mystery")),
                List.of(Fixtures.record("things/customer.json", shop)));
    }

    private ObjectNode record(String type, UUID actor) {
        return Fixtures.record("events/" + type + ".json", shop).put("actorId", actor.toString());
    }

    private static ValidatableResponse push(String token, ObjectNode batch) {
        return given().auth().oauth2(token).contentType(ContentType.JSON).body(batch.toString())
                .post("/v1/sync/push").then();
    }

    private int stored() throws SQLException {
        try (Connection c = database.getConnection(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT (SELECT count(*) FROM event WHERE shop_id = '" + shop
                        + "') + (SELECT count(*) FROM thing WHERE shop_id = '" + shop + "')")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
