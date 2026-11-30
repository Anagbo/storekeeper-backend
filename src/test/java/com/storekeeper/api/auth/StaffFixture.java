package com.storekeeper.api.auth;

import static io.restassured.RestAssured.given;

import io.restassured.http.ContentType;
import java.util.Map;
import java.util.UUID;

/** An owner with a salesperson who has changed the temp PIN and is signed in. */
final class StaffFixture {

    static final String TEMP_PIN = "305718";
    static final String NEW_PIN = "860241";

    AuthClient.Owner owner;
    String phone;
    String userId;
    UUID deviceId;
    String access;
    String refresh;

    static StaffFixture create(AuthClient client) {
        StaffFixture s = new StaffFixture();
        s.owner = client.newOwner();
        s.phone = AuthClient.newPhone();
        s.deviceId = UUID.randomUUID();
        s.userId = given().auth().oauth2(s.owner.access()).contentType(ContentType.JSON)
                .body(Map.of("name", "Kofi", "phone", s.phone, "tempPin", TEMP_PIN))
                .post("/v1/shops/" + s.owner.shopId + "/staff")
                .then().statusCode(201).extract().path("userId");
        Map<String, Object> session = client.changePin(s.phone, TEMP_PIN, NEW_PIN, s.deviceId)
                .statusCode(200).extract().jsonPath().getMap("");
        s.access = (String) session.get("accessToken");
        s.refresh = (String) session.get("refreshToken");
        return s;
    }
}
