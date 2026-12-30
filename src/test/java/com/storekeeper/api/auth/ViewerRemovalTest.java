package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Taking a viewer off the account, everywhere at once, and adding the same number again. */
@QuarkusTest
class ViewerRemovalTest {

    final AuthClient client = new AuthClient();

    @Test
    void aRemovedViewerIsOutOfEveryShopAndEveryPhoneAtOnce() {
        ViewerFixture v = ViewerFixture.create(client);
        UUID tablet = UUID.randomUUID();
        String onTablet = login(v, ViewerFixture.PIN, tablet).statusCode(200).extract().path("refreshToken");
        remove(v).statusCode(204);

        for (UUID shop : List.of(v.owner.shopId, v.shop2)) {
            pull(v.access(), shop).statusCode(403).body("error", equalTo("removed_from_shop"));
            given().auth().oauth2(v.access()).get("/v1/shops/" + shop + "/people").then().statusCode(403);
        }
        client.refresh(v.refresh(), v.deviceId).statusCode(403).body("error", equalTo("removed_from_shop"));
        client.refresh(onTablet, tablet).statusCode(403).body("error", equalTo("removed_from_shop"));
        login(v, ViewerFixture.PIN, tablet).statusCode(403).body("error", equalTo("removed_from_shop"));
        login(v, "111999", tablet).statusCode(401).body("error", equalTo("invalid_credentials"));

        assertEquals(List.of(), ViewersTest.list(v.ownerAccess));
        remove(v).statusCode(404).body("error", equalTo("not_found"));
        ViewersTest.setSeesProfit(v.ownerAccess, v.userId.toString(), false).statusCode(404);
    }

    /** The viewer once signed in on the owner's own phone: that must not keep the owner from removing it. */
    @Test
    void hisOldSignInDoesNotHoldAPhoneBack() {
        ViewerFixture v = ViewerFixture.create(client);
        StaffFixture kofi = StaffFixture.create(client);
        String owner = kofi.owner.access();
        String phone = AuthClient.newPhone();
        String id = ViewersTest.add(owner, "Kwame", phone, true).statusCode(201).extract().path("userId");
        ViewerFixture.changePin(client, phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN, kofi.deviceId,
                ViewerFixture.KNOWN_ROLES).statusCode(200);
        ViewersTest.call(owner, id, "/remove").statusCode(204);
        ViewersTest.owner(owner).get("/v1/devices").then().statusCode(200)
                .body("find { it.id == '" + kofi.deviceId + "' }.users.userId", not(hasItem(id)));
        ViewersTest.owner(owner).post("/v1/devices/" + kofi.deviceId + "/remove").then().statusCode(204);
        // Another owner's viewer on it still does.
        UUID shared = UUID.randomUUID();
        client.login(kofi.owner.phone, AuthClient.PIN, shared).statusCode(200);
        login(v, ViewerFixture.PIN, shared).statusCode(200);
        ViewersTest.owner(owner).post("/v1/devices/" + shared + "/remove").then().statusCode(409);
    }

    @Test
    void theSameOwnerMayAddHimAgain() {
        ViewerFixture v = ViewerFixture.create(client);
        String id = v.userId.toString();
        remove(v).statusCode(204);
        UUID third = UUID.randomUUID(); // a shop made while he was out
        ViewersTest.owner(v.ownerAccess).body(Map.of("shopId", third.toString(), "shopName", "Tema", "country", "GH"))
                .post("/v1/shops").then().statusCode(201);

        // Not another owner, and not as a salesperson.
        ViewersTest.add(client.newOwner().access(), "Kwame", v.phone, true).statusCode(409)
                .body("error", equalTo("phone_in_use"));
        PlansAuthTest.addStaff(v.owner, v.owner.shopId, v.phone).statusCode(409);
        ViewersTest.add(v.ownerAccess, "Nana Yaw", v.phone, false).statusCode(201).body("userId", equalTo(id));
        ViewersTest.add(v.ownerAccess, "Nana Yaw", v.phone, false).statusCode(409);

        assertEquals("Nana Yaw", ViewersTest.row(v.ownerAccess, id).getString("name"));
        assertEquals(false, ViewersTest.row(v.ownerAccess, id).getBoolean("seesProfit"));
        assertNull(ViewersTest.row(v.ownerAccess, id).get("lastSeenAt"), "not here since he was added again");
        client.refresh(v.refresh(), v.deviceId).statusCode(401); // the old sign-in stays ended
        login(v, ViewerFixture.PIN, v.deviceId).statusCode(401); // and so does the old PIN
        ViewerFixture.changePin(client, v.phone, StaffFixture.TEMP_PIN, ViewerFixture.NEW_PIN, v.deviceId,
                ViewerFixture.KNOWN_ROLES).statusCode(200)
                .body("userId", equalTo(id)).body("name", equalTo("Nana Yaw"))
                .body("shopIds", containsInAnyOrder(v.owner.shopId.toString(), v.shop2.toString(), third.toString()));
    }

    private ValidatableResponse login(ViewerFixture v, String pin, UUID device) {
        return ViewerFixture.login(client, v.phone, pin, device, ViewerFixture.KNOWN_ROLES);
    }

    static ValidatableResponse remove(ViewerFixture v) {
        return ViewersTest.call(v.ownerAccess, v.userId.toString(), "/remove");
    }

    static ValidatableResponse pull(String access, UUID shop) {
        return given().auth().oauth2(access).queryParam("shopId", shop.toString()).get("/v1/sync/pull").then();
    }
}
