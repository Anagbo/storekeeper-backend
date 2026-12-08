package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runs every sign-in path, right and wrong, and checks that no secret or full phone reaches the log. */
@QuarkusTest
class LogSafetyTest {

    final AuthClient client = new AuthClient();
    final List<String> lines = Collections.synchronizedList(new ArrayList<>());
    final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            StringBuilder sb = new StringBuilder(String.valueOf(
                    r instanceof ExtLogRecord e ? e.getFormattedMessage() : r.getMessage()));
            if (r.getParameters() != null) {
                for (Object p : r.getParameters()) {
                    sb.append(' ').append(p);
                }
            }
            if (r.getThrown() != null) {
                sb.append(' ').append(r.getThrown());
            }
            lines.add(sb.toString());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    MovableClock clock;

    @BeforeEach
    void listen() {
        clock = MovableClock.install();
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
    }

    @AfterEach
    void stop() {
        Logger.getLogger("").removeHandler(capture);
    }

    @Test
    void logsHoldNoPinCodeTokenOrFullPhone() {
        List<String> secrets = new ArrayList<>();
        AuthClient.Owner o = client.newOwner();
        String code = (String) o.session.get("recoveryCode");
        secrets.addAll(List.of(o.phone, o.phone.substring(1), AuthClient.PIN, code, code.replace("-", ""),
                o.refresh(), o.access()));

        for (int i = 0; i < 5; i++) {
            client.login(o.phone, "918273", o.deviceId); // wrong, then locked
        }
        secrets.add("918273");
        client.register(o.phone, AuthClient.PIN, UUID.randomUUID(), UUID.randomUUID()); // refused
        String next = client.recover(o.phone, code, "564738", UUID.randomUUID()).statusCode(200)
                .extract().path("recoveryCode");
        secrets.addAll(List.of("564738", next));
        String r2 = client.refresh(o.refresh()).extract().path("refreshToken"); // revoked by recovery: refused

        String staffPhone = AuthClient.newPhone();
        String owner = client.login(o.phone, "564738", UUID.randomUUID()).statusCode(200).extract().path("accessToken");
        given().auth().oauth2(owner).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", staffPhone, "tempPin", "650417"))
                .post("/v1/shops/" + o.shopId + "/staff").then().statusCode(201);
        Map<String, Object> staff = client.changePin(staffPhone, "650417", "390582", UUID.randomUUID())
                .statusCode(200).extract().jsonPath().getMap("");
        String sr = (String) staff.get("refreshToken");
        String sr2 = client.refresh(sr).statusCode(200).extract().path("refreshToken");
        client.refresh(sr); // reuse: the family is revoked and a warning logged
        secrets.addAll(List.of(staffPhone, staffPhone.substring(1), "650417", "390582", sr, sr2));
        if (r2 != null) {
            secrets.add(r2);
        }

        // Grace window: the reply to a refresh is lost and the old token comes back from the same device.
        UUID ownerDevice = UUID.randomUUID();
        Map<String, Object> os = client.login(o.phone, "564738", ownerDevice).statusCode(200)
                .extract().jsonPath().getMap("");
        String or1 = (String) os.get("refreshToken");
        String lost = client.refresh(or1, ownerDevice).statusCode(200).extract().path("refreshToken");
        String or3 = client.refresh(or1, ownerDevice).statusCode(200).extract().path("refreshToken");
        secrets.addAll(List.of(or1, lost, or3, (String) os.get("accessToken")));

        // New recovery code: a wrong PIN, then the right one. A new rate-limit window first,
        // since the steps above used up most of this phone's attempts.
        clock.advance(Duration.ofMinutes(16));
        String ownerAccess = (String) os.get("accessToken");
        given().header("X-Forwarded-For", client.ip).auth().oauth2(ownerAccess).contentType(ContentType.JSON)
                .body(Map.of("pin", "102938")).post("/v1/auth/new-recovery-code").then().statusCode(401);
        String made = given().header("X-Forwarded-For", client.ip).auth().oauth2(ownerAccess)
                .contentType(ContentType.JSON).body(Map.of("pin", "564738"))
                .post("/v1/auth/new-recovery-code").then().statusCode(200).extract().path("recoveryCode");
        secrets.addAll(List.of("102938", made, made.replace("-", "")));

        // Refused bearer tokens: tampered (401) and a salesperson on an owner endpoint (403).
        String[] parts = ownerAccess.split("\\.");
        String tampered = parts[0] + "." + parts[1] + "." + new StringBuilder(parts[2]).reverse();
        given().auth().oauth2(tampered).get("/v1/devices").then().statusCode(401);
        given().auth().oauth2((String) staff.get("accessToken")).get("/v1/devices").then().statusCode(403);
        secrets.addAll(List.of(tampered, parts[2], (String) staff.get("accessToken")));

        assertTrue(lines.stream().anyMatch(l -> l.contains(AuthService.REFRESH_GRACE_USED)), "expected the grace warning");
        assertTrue(lines.stream().anyMatch(l -> l.contains("made a new recovery code")),
                "expected the new-code line in the log");
        assertTrue(lines.stream().anyMatch(l -> l.contains("reused")), "expected the reuse warning in the log");
        assertTrue(lines.stream().anyMatch(l -> l.contains("locked")), "expected the lock warning in the log");
        for (String line : List.copyOf(lines)) {
            for (String s : secrets) {
                assertFalse(line.contains(s), "log line leaks a secret or full phone: " + line);
            }
        }
    }

    /**
     * Access reasons (removed_from_shop, moved_shop, device_revoked) on sync, refresh and sign-in,
     * right PIN and wrong. No PIN, token or full phone in the log.
     */
    @Test
    void logsOfAccessReasonsHoldNoSecrets() {
        StaffFixture removed = StaffFixture.create(client);
        StaffEndpointsTest.remove(removed.owner.access(), removed.owner.shopId, removed.userId).statusCode(204);
        StaffEndpointsTest.pull(removed.access, removed.owner.shopId).statusCode(403);
        client.refresh(removed.refresh).statusCode(403);
        client.login(removed.phone, "907153", removed.deviceId).statusCode(401);
        client.login(removed.phone, StaffFixture.NEW_PIN, removed.deviceId).statusCode(403);

        StaffFixture moved = StaffFixture.create(client);
        UUID second = UUID.randomUUID();
        given().auth().oauth2(moved.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("shopId", second.toString(), "shopName", "Second", "country", "GH"))
                .post("/v1/shops").then().statusCode(201);
        StaffEndpointsTest.move(moved.owner.access(), moved.owner.shopId, moved.userId, second).statusCode(204);
        StaffEndpointsTest.pull(moved.access, moved.owner.shopId).statusCode(403);

        StaffFixture phone = StaffFixture.create(client);
        given().auth().oauth2(phone.owner.access()).post("/v1/devices/" + phone.deviceId + "/remove")
                .then().statusCode(204);
        StaffEndpointsTest.pull(phone.access, phone.owner.shopId).statusCode(403);
        client.refresh(phone.refresh).statusCode(403);
        client.login(phone.phone, StaffFixture.NEW_PIN, phone.deviceId).statusCode(403);

        List<String> secrets = new ArrayList<>();
        for (StaffFixture s : List.of(removed, moved, phone)) {
            secrets.addAll(List.of(s.phone, s.phone.substring(1), s.owner.phone, s.owner.phone.substring(1),
                    s.access, s.refresh, s.owner.access(), s.owner.refresh()));
        }
        List<String> pins = List.of(StaffFixture.NEW_PIN, StaffFixture.TEMP_PIN, AuthClient.PIN, "907153");
        assertTrue(lines.stream().anyMatch(l -> l.contains("removed from their shop")),
                "expected the removed sign-in line");
        for (String line : List.copyOf(lines)) {
            for (String s : secrets) {
                assertFalse(line.contains(s), "log line leaks a token or full phone: " + line);
            }
            String bare = line.replaceAll("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "");
            for (String pin : pins) {
                assertFalse(bare.contains(pin), "log line leaks a PIN: " + line);
            }
        }
    }

    /** Seller PINs: set, reset, changed on the phone, refused. No PIN, salt or hash in the log. */
    @Test
    void logsHoldNoSellerPinSaltOrHash() {
        StaffFixture s = StaffFixture.create(client);
        String base = "/v1/shops/" + s.owner.shopId + "/devices/" + s.deviceId;
        String owner = s.owner.access();
        given().auth().oauth2(owner).contentType(ContentType.JSON).body(Map.of("shared", true))
                .post(base + "/shared").then().statusCode(204);
        given().auth().oauth2(owner).contentType(ContentType.JSON).body(Map.of("userId", s.userId))
                .post(base + "/sellers").then().statusCode(204);
        List<String> pins = List.of("6813", "2957", "8046", "31975");
        given().auth().oauth2(owner).contentType(ContentType.JSON).body(Map.of("pin", "31975"))
                .post(base + "/sellers/" + s.userId + "/pin").then().statusCode(400); // 5 digits: refused
        List<String> secrets = new ArrayList<>();
        for (String pin : List.of("6813", "2957")) { // set, then reset
            given().auth().oauth2(owner).contentType(ContentType.JSON).body(Map.of("pin", pin))
                    .post(base + "/sellers/" + s.userId + "/pin").then().statusCode(204);
            Map<String, Object> seller = given().auth().oauth2(s.access).queryParam("shopId", s.owner.shopId.toString())
                    .get("/v1/device/sellers").then().statusCode(200).extract().jsonPath().getMap("sellers[0]");
            secrets.addAll(List.of((String) seller.get("salt"), (String) seller.get("hash")));
        }
        int version = given().auth().oauth2(s.access).queryParam("shopId", s.owner.shopId.toString())
                .get("/v1/device/sellers").then().extract().jsonPath().getInt("sellers[0].pinVersion");
        SellerPins.Hashed mine = SellerPins.hash("8046");
        // Kept, then the same base version again: refused with pin_version_conflict.
        for (int status : List.of(200, 409)) {
            given().header("X-Forwarded-For", client.ip).auth().oauth2(s.access).contentType(ContentType.JSON)
                    .body(Map.of("shopId", s.owner.shopId.toString(), "baseVersion", version, "salt", mine.salt(),
                            "hash", mine.hash()))
                    .post("/v1/device/sellers/" + s.userId + "/pin").then().statusCode(status);
        }
        given().header("X-Forwarded-For", client.ip).auth().oauth2(s.access).contentType(ContentType.JSON)
                .body(Map.of("shopId", s.owner.shopId.toString(), "baseVersion", version + 1, "salt", mine.salt(),
                        "hash", "bad" + mine.hash()))
                .post("/v1/device/sellers/" + s.userId + "/pin").then().statusCode(400);
        secrets.addAll(List.of(mine.salt(), mine.hash()));

        assertTrue(lines.stream().anyMatch(l -> l.contains("set the seller PIN")), "expected the owner's PIN line");
        assertTrue(lines.stream().anyMatch(l -> l.contains("changed the seller PIN")), "expected the phone's PIN line");
        for (String line : List.copyOf(lines)) {
            for (String secret : secrets) {
                assertFalse(line.contains(secret), "log line leaks a seller salt or hash: " + line);
            }
            // Short PINs could appear inside an id by chance, so ids are taken out first.
            String bare = line.replaceAll("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "");
            for (String pin : pins) {
                assertFalse(bare.matches("(?s).*(?<![0-9A-Za-z])" + pin + "(?![0-9A-Za-z]).*"),
                        "log line leaks a seller PIN: " + line);
            }
        }
    }
}
