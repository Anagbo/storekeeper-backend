package com.storekeeper.api.sync;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

import io.quarkus.test.junit.QuarkusTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Switch storekeeper.dev.reject-pushed-records off (the default): the same push is accepted. */
@QuarkusTest
class DevRejectSwitchOffTest {

    @Test
    void switchOffAcceptsThePush() {
        UUID e = UUID.randomUUID();
        DevRejectSwitchTest.push(UUID.randomUUID(), e).then().statusCode(200)
                .body("acceptedIds", contains(e.toString()))
                .body("rejected", empty());
    }
}
