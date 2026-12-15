package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** rules_global.receipt_identity: the random shop code, without a database. */
class ShopCodesTest {

    @Test
    void theAlphabetIs32SymbolsWithoutIO01() {
        assertEquals("ABCDEFGHJKLMNPQRSTUVWXYZ23456789", ShopCodes.ALPHABET);
        assertEquals(32, ShopCodes.ALPHABET.chars().distinct().count());
    }

    @Test
    void aCodeIsFourSymbolsOfTheAlphabetOnly() {
        Random rng = new Random(20261215L);
        for (int i = 0; i < 10_000; i++) {
            String code = ShopCodes.random(rng);
            assertEquals(4, code.length(), code);
            assertTrue(code.matches("[A-HJ-NP-Z2-9]{4}"), code);
            for (char bad : "IO01".toCharArray()) {
                assertFalse(code.indexOf(bad) >= 0, code);
            }
            assertEquals(code.toUpperCase(java.util.Locale.ROOT), code);
        }
    }

    @Test
    void theSameSeedGivesTheSameCodes() {
        Random a = new Random(42L);
        Random b = new Random(42L);
        List<String> first = new ArrayList<>();
        List<String> second = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            first.add(ShopCodes.random(a));
            second.add(ShopCodes.random(b));
        }
        assertEquals(first, second);
    }

    @Test
    void manyDrawsUseTheWholeAlphabet() {
        Random rng = new Random(7L);
        Set<Character> seen = new TreeSet<>();
        for (int i = 0; i < 2_000; i++) {
            for (char ch : ShopCodes.random(rng).toCharArray()) {
                seen.add(ch);
            }
        }
        Set<Character> all = new TreeSet<>();
        for (char ch : ShopCodes.ALPHABET.toCharArray()) {
            all.add(ch);
        }
        assertEquals(all, seen);
    }
}
