package com.storekeeper.api.auth;

import java.util.regex.Pattern;

/**
 * Phone numbers are identifiers only (not verified, no SMS in v1). The client sends
 * them in international form ({@code +233...}); spaces, dashes and brackets are dropped.
 * Never log a full number: use {@link #mask}.
 */
public final class Phones {

    private static final Pattern VALID = Pattern.compile("\\+?[0-9]{8,15}");

    private Phones() {
    }

    /** The stored form, or null when it is not a phone number. */
    public static String normalise(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.replaceAll("[\\s\\-().]", "");
        return VALID.matcher(s).matches() ? s : null;
    }

    /** All but the last 3 digits replaced by {@code *}. */
    public static String mask(String phone) {
        if (phone == null) {
            return "null";
        }
        int keep = Math.min(3, phone.length());
        return "*".repeat(phone.length() - keep) + phone.substring(phone.length() - keep);
    }
}
