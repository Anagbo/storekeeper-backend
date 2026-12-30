package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;

import io.agroal.api.AgroalDataSource;
import io.quarkus.arc.Arc;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An owner with two shops and a viewer of both who is signed in. The viewer's rows are inserted here,
 * with a PIN of his own; {@code ViewersTest} adds one through the endpoint.
 */
final class ViewerFixture {

    static final String PIN = "739164";
    static final String NEW_PIN = "640275";
    /** What an app that knows the role sends at sign-in. */
    static final List<String> KNOWN_ROLES = List.of("owner", "salesperson", "viewer");

    AuthClient.Owner owner;
    /** The owner's token that covers both shops. */
    String ownerAccess;
    UUID shop2;
    String phone;
    UUID userId;
    UUID deviceId;
    Map<String, Object> session;

    static ViewerFixture create(AuthClient client) {
        ViewerFixture v = new ViewerFixture();
        v.owner = client.newOwner();
        v.shop2 = UUID.randomUUID();
        v.ownerAccess = given().auth().oauth2(v.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", v.shop2.toString(), "shopName", "Kumasi Branch", "country", "GH"))
                .post("/v1/shops").then().statusCode(201).extract().path("accessToken");
        v.phone = AuthClient.newPhone();
        v.userId = insert(v.phone, false, v.owner.shopId, v.shop2);
        v.deviceId = UUID.randomUUID();
        v.session = login(client, v.phone, PIN, v.deviceId, KNOWN_ROLES).statusCode(200)
                .extract().jsonPath().getMap("");
        return v;
    }

    String access() {
        return (String) session.get("accessToken");
    }

    String refresh() {
        return (String) session.get("refreshToken");
    }

    /** A viewer account with {@link #PIN} and a membership in each shop. */
    static UUID insert(String phone, boolean mustChangePin, UUID... shopIds) {
        UUID id = UUID.randomUUID();
        try (Connection c = Arc.container().instance(AgroalDataSource.class).get().getConnection()) {
            Sql.update(c, """
                    INSERT INTO app_user (id, phone, pin_hash, name, created_at, must_change_pin, role)
                    VALUES (?, ?, ?, 'Nana', ?, ?, 'viewer')""", id, phone, SecretHash.hash(PIN), Instant.now(),
                    mustChangePin);
            for (UUID shopId : shopIds) {
                Sql.update(c, "INSERT INTO membership (user_id, shop_id, role, created_at) VALUES (?, ?, 'viewer', ?)",
                        id, shopId, Instant.now());
            }
            Sql.update(c, """
                    INSERT INTO viewer_link (id, owner_id, viewer_id, added_at, added_by)
                    SELECT ?, o.user_id, ?, now(), o.user_id FROM membership o WHERE o.shop_id = ? AND o.role = 'owner'""",
                    UUID.randomUUID(), id, shopIds[0]);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return id;
    }

    /** Signs in; {@code knownRoles} null leaves the field out, as an older app does. */
    static ValidatableResponse login(AuthClient client, String phone, String pin, UUID deviceId,
            List<String> knownRoles) {
        Map<String, Object> body = new HashMap<>(Map.of("phone", phone, "pin", pin, "deviceId", deviceId.toString(),
                "deviceName", "Nana's phone"));
        if (knownRoles != null) {
            body.put("knownRoles", knownRoles);
        }
        return client.post("/v1/auth/login", body);
    }

    static ValidatableResponse changePin(AuthClient client, String phone, String pin, String newPin, UUID deviceId,
            List<String> knownRoles) {
        Map<String, Object> body = new HashMap<>(Map.of("phone", phone, "pin", pin, "newPin", newPin,
                "deviceId", deviceId.toString(), "deviceName", "Nana's phone"));
        if (knownRoles != null) {
            body.put("knownRoles", knownRoles);
        }
        return client.post("/v1/auth/change-pin", body);
    }

    static ValidatableResponse recover(AuthClient client, String phone, String code, String newPin, UUID deviceId,
            List<String> knownRoles) {
        Map<String, Object> body = new HashMap<>(Map.of("phone", phone, "recoveryCode", code, "newPin", newPin,
                "deviceId", deviceId.toString(), "deviceName", "Nana's phone"));
        if (knownRoles != null) {
            body.put("knownRoles", knownRoles);
        }
        return client.post("/v1/auth/recover-owner-pin", body);
    }
}
