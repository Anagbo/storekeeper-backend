package com.storekeeper.api.auth;

import java.util.Set;

/**
 * PINs a person may not choose because they are among the first a stranger tries (audit S-6):
 * one digit six times, a run up or down the keypad digits, a pair or a triple repeated, and the
 * common choices in {@link #COMMON}. Only a PIN being chosen is checked (registration, a new PIN on
 * change-pin and on recovery); a temp PIN the owner gives and any PIN already in use keep working.
 */
final class WeakPins {

    /** The answer to a weak chosen PIN: 400 {@code pin_too_weak}. */
    static final String CODE = "pin_too_weak";

    /** Common choices, also those the rules below already catch; the one list to extend. */
    static final Set<String> COMMON = Set.of(
            "000000", "111111", "123456", "654321", "112233", "121212", "123123", "666666", "888888",
            "520520", "696969", "159753", "123321", "007007", "202020", "147258", "258369", "147852",
            "789456", "102030", "112211");

    private WeakPins() {
    }

    static boolean isWeak(String pin) {
        return COMMON.contains(pin) || repeats(pin, 1) || repeats(pin, 2) || repeats(pin, 3) || run(pin, 1)
                || run(pin, -1);
    }

    /** The first {@code period} digits again and again: 777777, 454545, 908908. */
    private static boolean repeats(String pin, int period) {
        for (int i = period; i < pin.length(); i++) {
            if (pin.charAt(i) != pin.charAt(i - period)) {
                return false;
            }
        }
        return true;
    }

    /** Each digit one up (or down) from the one before, 9 and 0 next to each other: 345678, 890123, 210987. */
    private static boolean run(String pin, int step) {
        for (int i = 1; i < pin.length(); i++) {
            if ((pin.charAt(i) - '0') != Math.floorMod(pin.charAt(i - 1) - '0' + step, 10)) {
                return false;
            }
        }
        return true;
    }
}
