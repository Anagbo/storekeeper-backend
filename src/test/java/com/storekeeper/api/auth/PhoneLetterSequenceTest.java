package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The order of phone letters: A to Z, then AA, AB ... AZ, BA ... ZZ (702 in all). */
class PhoneLetterSequenceTest {

    static Set<String> firstLetters(int count) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            out.add(PhoneLetters.letterAt(i));
        }
        return out;
    }

    @Test
    void aIsFirst() {
        assertEquals("A", PhoneLetters.nextLetter(Set.of()));
        assertEquals("B", PhoneLetters.nextLetter(Set.of("A")));
    }

    @Test
    void afterAToZComesAA() {
        assertEquals("Z", PhoneLetters.letterAt(25));
        assertEquals("AA", PhoneLetters.nextLetter(firstLetters(26)));
        assertEquals("AB", PhoneLetters.nextLetter(firstLetters(27)));
        assertEquals("AZ", PhoneLetters.letterAt(51));
        assertEquals("BA", PhoneLetters.nextLetter(firstLetters(52)));
    }

    @Test
    void zzIsLastAndNoneAfterIt() {
        assertEquals(702, PhoneLetters.MAX_PHONES);
        assertEquals("ZZ", PhoneLetters.letterAt(701));
        assertEquals("ZZ", PhoneLetters.nextLetter(firstLetters(701)));
        assertNull(PhoneLetters.nextLetter(firstLetters(702)));
        assertThrows(IllegalArgumentException.class, () -> PhoneLetters.letterAt(702));
        assertThrows(IllegalArgumentException.class, () -> PhoneLetters.letterAt(-1));
    }

    @Test
    void the702LettersAreDistinctAndOneOrTwoUppercaseLetters() {
        Set<String> all = firstLetters(702);
        assertEquals(702, all.size());
        for (String l : all) {
            assertTrue(l.matches("[A-Z]{1,2}"), l);
        }
    }

    @Test
    void gapsAreFilledInOrder() {
        Set<String> taken = new HashSet<>(firstLetters(60));
        taken.remove("C");
        taken.remove("AQ");
        assertEquals("C", PhoneLetters.nextLetter(taken));
        taken.add("C");
        assertEquals("AQ", PhoneLetters.nextLetter(taken));
        taken.add("AQ");
        assertEquals(PhoneLetters.letterAt(60), PhoneLetters.nextLetter(taken));
        // Letters outside the order (none are stored, the column refuses them) change nothing.
        assertEquals("A", PhoneLetters.nextLetter(Set.of("AAA", "a", "")));
    }
}
