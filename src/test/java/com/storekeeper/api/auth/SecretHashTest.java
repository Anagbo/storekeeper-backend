package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SecretHashTest {

    @Test
    void pinHashMatchesOnlyItsPin() {
        String stored = SecretHash.hash("482913");
        assertTrue(stored.startsWith("pbkdf2-sha256$600000$"));
        assertTrue(SecretHash.matches("482913", stored));
        assertFalse(SecretHash.matches("482914", stored));
        assertFalse(SecretHash.matches("482913", "garbage"));
        assertFalse(SecretHash.matches(null, stored));
    }

    @Test
    void saltIsPerHash() {
        assertNotEquals(SecretHash.hash("111111"), SecretHash.hash("111111"));
    }

    @Test
    void iterationsAreAtLeast600k() {
        assertTrue(SecretHash.ITERATIONS >= 600_000);
    }

    @Test
    void tokenHashIsStableAndTokensAreRandom() {
        String t = SecretHash.newToken();
        assertEquals(43, t.length());
        assertEquals(SecretHash.tokenHash(t), SecretHash.tokenHash(t));
        assertNotEquals(t, SecretHash.newToken());
    }

    @Test
    void recoveryCodeIsTwelveGroupedCharacters() {
        String code = RecoveryCodes.generate();
        assertTrue(code.matches("[2-9A-HJKMNP-Z]{4}-[2-9A-HJKMNP-Z]{4}-[2-9A-HJKMNP-Z]{4}"), code);
        String plain = code.replace("-", "");
        assertEquals(plain, RecoveryCodes.normalise(code.toLowerCase().replace("-", " ")));
        assertEquals("", RecoveryCodes.normalise("O0O0-1111-IIII"));
        assertEquals("", RecoveryCodes.normalise("ABC"));
    }
}
