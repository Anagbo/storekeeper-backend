package com.storekeeper.api.auth;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * Owner recovery codes: 12 characters from a 31-letter alphabet without look-alikes
 * (no 0, O, 1, I, L), shown as {@code ABCD-EFGH-JKMN}. About 59 bits.
 */
public final class RecoveryCodes {

    private static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final int LENGTH = 12;

    private RecoveryCodes() {
    }

    /** A new code, grouped by four with dashes. */
    public static String generate() {
        StringBuilder sb = new StringBuilder(LENGTH + 2);
        for (int i = 0; i < LENGTH; i++) {
            if (i > 0 && i % 4 == 0) {
                sb.append('-');
            }
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /** The code as hashed: upper case, dashes and spaces removed. Empty if it cannot be a code. */
    public static String normalise(String typed) {
        if (typed == null) {
            return "";
        }
        String s = typed.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        return s.length() == LENGTH && s.chars().allMatch(c -> ALPHABET.indexOf(c) >= 0) ? s : "";
    }
}
