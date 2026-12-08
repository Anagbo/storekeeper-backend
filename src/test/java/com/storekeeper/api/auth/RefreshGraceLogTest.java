package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Each use of the refresh grace window writes one refresh_grace_used line and counts once; a normal refresh neither. */
@QuarkusTest
class RefreshGraceLogTest {

    final AuthClient client = new AuthClient();
    final List<String> lines = Collections.synchronizedList(new ArrayList<>());
    final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            lines.add(String.valueOf(r instanceof ExtLogRecord e ? e.getFormattedMessage() : r.getMessage()));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @Inject
    MeterRegistry metrics;

    @BeforeEach
    void listen() {
        // The app has no registry backend yet, so meters are no-ops; give the composite an in-memory one.
        if (metrics instanceof CompositeMeterRegistry composite
                && composite.getRegistries().stream().noneMatch(SimpleMeterRegistry.class::isInstance)) {
            composite.add(new SimpleMeterRegistry());
        }
        MovableClock.install();
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
    }

    @AfterEach
    void stop() {
        Logger.getLogger("").removeHandler(capture);
    }

    double counted() {
        return metrics.counter(AuthService.REFRESH_GRACE_USED).count();
    }

    List<String> graceLines() {
        return List.copyOf(lines).stream().filter(l -> l.contains(AuthService.REFRESH_GRACE_USED)).toList();
    }

    @Test
    void aNormalRefreshWritesNoGraceLine() {
        AuthClient.Owner o = client.newOwner();
        double before = counted();
        String r2 = client.refresh(o.refresh(), o.deviceId).statusCode(200).extract().path("refreshToken");
        client.refresh(r2, o.deviceId).statusCode(200);
        assertEquals(List.of(), graceLines());
        assertEquals(before, counted());
    }

    @Test
    void eachGraceUseWritesOneLineWithShopAndDeviceAndNoToken() {
        AuthClient.Owner o = client.newOwner();
        double before = counted();
        String lost = client.refresh(o.refresh(), o.deviceId).statusCode(200).extract().path("refreshToken");
        String r3 = client.refresh(o.refresh(), o.deviceId).statusCode(200).extract().path("refreshToken");

        List<String> found = graceLines();
        assertEquals(1, found.size(), "one line per grace use: " + found);
        assertEquals(before + 1, counted());
        String line = found.get(0);
        assertTrue(line.startsWith(AuthService.REFRESH_GRACE_USED + " "), line);
        assertTrue(line.contains("shop=" + o.shopId), line);
        assertTrue(line.contains("device=" + o.deviceId), line);
        for (String token : List.of(o.refresh(), lost, r3, o.access())) {
            assertFalse(line.contains(token), "grace line holds a token: " + line);
        }

        // A second grace use (the replacement was lost again): one more line, one more count.
        client.refresh(o.refresh(), o.deviceId).statusCode(200);
        assertEquals(2, graceLines().size());
        assertEquals(before + 2, counted());
    }
}
