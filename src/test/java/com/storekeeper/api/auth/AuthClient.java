package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;

import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Calls the sign-in endpoints the way the app does. One instance per test, with its own IP. */
final class AuthClient {

    static final String PIN = "482913";

    final String ip = "10." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(256)
            + "." + ThreadLocalRandom.current().nextInt(1, 255);

    /**
     * A phone number no other call gets: +233, the number of this JVM (7 digits) and a counter (5 digits), so it
     * also never meets the fixed 12-digit numbers of the tests. The counter is a system property, because Quarkus
     * loads the test classes anew for each test profile, and a static field would start again in the same JVM.
     */
    static String newPhone() {
        long n;
        synchronized (System.getProperties()) {
            n = Long.getLong("storekeeper.test.phones", 0) + 1;
            System.setProperty("storekeeper.test.phones", Long.toString(n));
        }
        return String.format("+233%07d%05d", ProcessHandle.current().pid() % 10_000_000, n);
    }

    RequestSpecification req() {
        return given().header("X-Forwarded-For", ip).contentType(ContentType.JSON);
    }

    ValidatableResponse post(String path, Map<String, ?> body) {
        return req().body(body).post(path).then();
    }

    ValidatableResponse register(String phone, String pin, UUID shopId, UUID deviceId) {
        return register(phone, pin, UUID.randomUUID().toString(), shopId, deviceId);
    }

    /** Signs up with {@code userId} as the id the phone made. */
    ValidatableResponse register(String phone, String pin, String userId, UUID shopId, UUID deviceId) {
        return post("/v1/auth/register-shop", Map.of("phone", phone, "pin", pin, "name", "Ama", "userId", userId,
                "shopId", shopId.toString(), "shopName", "Ama Provisions", "country", "GH",
                "deviceId", deviceId.toString(), "deviceName", "Ama's phone"));
    }

    ValidatableResponse login(String phone, String pin, UUID deviceId) {
        return post("/v1/auth/login", Map.of("phone", phone, "pin", pin, "deviceId", deviceId.toString(),
                "deviceName", "phone"));
    }

    ValidatableResponse changePin(String phone, String pin, String newPin, UUID deviceId) {
        return post("/v1/auth/change-pin", Map.of("phone", phone, "pin", pin, "newPin", newPin,
                "deviceId", deviceId.toString(), "deviceName", "phone"));
    }

    ValidatableResponse recover(String phone, String code, String newPin, UUID deviceId) {
        return post("/v1/auth/recover-owner-pin", Map.of("phone", phone, "recoveryCode", code, "newPin", newPin,
                "deviceId", deviceId.toString(), "deviceName", "phone"));
    }

    ValidatableResponse refresh(String refreshToken) {
        return post("/v1/auth/refresh", Map.of("refreshToken", refreshToken));
    }

    ValidatableResponse refresh(String refreshToken, UUID deviceId) {
        return post("/v1/auth/refresh", Map.of("refreshToken", refreshToken, "deviceId", deviceId.toString()));
    }

    ValidatableResponse logout(String refreshToken) {
        return post("/v1/auth/logout", Map.of("refreshToken", refreshToken));
    }

    /** Registers a new owner with one shop and returns the session. */
    Owner newOwner() {
        Owner o = new Owner(newPhone(), UUID.randomUUID(), UUID.randomUUID());
        o.session = register(o.phone, PIN, o.shopId, o.deviceId).statusCode(201).extract().jsonPath().getMap("");
        return o;
    }

    static final class Owner {
        final String phone;
        final UUID shopId;
        final UUID deviceId;
        Map<String, Object> session;

        Owner(String phone, UUID shopId, UUID deviceId) {
            this.phone = phone;
            this.shopId = shopId;
            this.deviceId = deviceId;
        }

        String access() {
            return (String) session.get("accessToken");
        }

        String refresh() {
            return (String) session.get("refreshToken");
        }
    }
}
