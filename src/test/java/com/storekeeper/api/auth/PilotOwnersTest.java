package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The pilot owner list fails closed: in prod an empty or missing PILOT_OWNER_PHONES lets nobody register. */
class PilotOwnersTest {

    static PilotOwners owners(String list, boolean openWithoutList) {
        PilotOwners p = new PilotOwners();
        p.listed = Optional.ofNullable(list);
        p.openWithoutList = openWithoutList;
        p.load();
        return p;
    }

    @Test
    void anEmptyOrMissingListClosesRegistrationUnlessTheProfileOpensIt() {
        for (String list : new String[] {null, "", " , ", "not-a-phone"}) {
            assertFalse(owners(list, false).mayRegister("+233241000001"), "list " + list);
            assertTrue(owners(list, true).mayRegister("+233241000001"), "dev/test, list " + list);
        }
    }

    @Test
    void aListIsEnforcedInEveryProfile() {
        for (boolean open : new boolean[] {false, true}) {
            PilotOwners p = owners("+233 24 100 0001", open);
            assertTrue(p.mayRegister("+233241000001"));
            assertFalse(p.mayRegister("+233241000002"));
        }
    }

    @Test
    void entriesAreNormalisedLikeEveryOtherNumber() {
        assertEquals(Set.of("+233241000001", "+233241000002", "0241000003"),
                PilotOwners.parse(" +233 24 100 0001,+233-24-100-0002 ,, (024) 100 0003, x"));
    }

    @Test
    void onlyTheDevAndTestProfilesOpenRegistrationWithoutAList() throws IOException {
        String key = "storekeeper.registration.open-without-allowlist";
        assertNull(load("application-prod.properties").getProperty(key));
        assertNull(load("application-prod.properties").getProperty("pilot.owner-phones"));
        assertEquals("true", load("application-dev.properties").getProperty(key));
        assertEquals("true", load("application-test.properties").getProperty(key));
    }

    static Properties load(String file) throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(Path.of("src/main/resources", file))) {
            p.load(in);
        }
        return p;
    }
}
