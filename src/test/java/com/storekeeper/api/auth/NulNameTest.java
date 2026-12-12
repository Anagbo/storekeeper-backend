package com.storekeeper.api.auth;

import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Audit S-16: the character U+0000 in a name is a 400, not a database error. */
@QuarkusTest
class NulNameTest {

    final AuthClient client = new AuthClient();

    Map<String, String> register(String name, String shopName) {
        return Map.of("phone", AuthClient.newPhone(), "pin", AuthClient.PIN, "name", name,
                "userId", UUID.randomUUID().toString(), "shopId", UUID.randomUUID().toString(),
                "shopName", shopName, "country", "GH", "deviceId", UUID.randomUUID().toString(),
                "deviceName", "phone");
    }

    @Test
    void aNulInANameIsA400() {
        client.post("/v1/auth/register-shop", register("Ama\u0000", "Shop")).statusCode(400)
                .body("error", equalTo("invalid_name"));
        client.post("/v1/auth/register-shop", register("Ama", "Sh\u0000op")).statusCode(400)
                .body("error", equalTo("invalid_shopName"));
        client.post("/v1/auth/login", Map.of("phone", AuthClient.newPhone(), "pin", AuthClient.PIN,
                "deviceId", UUID.randomUUID().toString(), "deviceName", "pho\u0000ne"))
                .statusCode(400).body("error", equalTo("invalid_deviceName"));
    }

    @Test
    void aStaffNameWithANulIsA400() {
        AuthClient.Owner o = client.newOwner();
        ReinstateStaffTest.add(o.access(), o.shopId, "Kofi\u0000", AuthClient.newPhone()).statusCode(400)
                .body("error", equalTo("invalid_name"));
    }
}
