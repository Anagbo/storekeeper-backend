package com.storekeeper.api.sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The example events are used together by the app, so no two of them may share an id. */
class FixtureIdTest {

    @Test
    void noTwoEventFixturesShareAnId() throws IOException {
        Map<String, String> fileOfId = new HashMap<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(Path.of("contract", "events"), "*.json")) {
            for (Path file : files) {
                String id = Fixtures.JSON.readTree(file.toFile()).path("id").asText();
                String name = file.getFileName().toString();
                String other = fileOfId.put(id, name);
                assertNull(other, () -> name + " and " + other + " share the id " + id);
            }
        }
        assertFalse(fileOfId.isEmpty());
    }
}
