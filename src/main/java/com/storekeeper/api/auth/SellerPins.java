package com.storekeeper.api.auth;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Seller PINs on a shared phone: 4 digits, checked on the phone (it works offline), so the phone
 * must be able to compute the same hash with WebCrypto or plain JavaScript. A convenience lock so
 * nobody sells under another name; never an account PIN. Parameters (also in contract/README.md):
 * PBKDF2-HMAC-SHA256 over the PIN's UTF-8 bytes, {@value #ITERATIONS} iterations, a random
 * {@value #SALT_BYTES}-byte salt, a {@value #HASH_BYTES}-byte hash, salt and hash in standard
 * base64 with padding. Far fewer iterations than {@link SecretHash}, because a phone without
 * WebCrypto has to run them in JavaScript; with 10 000 possible PINs the hash protects nothing
 * against someone who holds it either way.
 *
 * <p>Never log a seller PIN, salt or hash.
 */
public final class SellerPins {

    public static final String ALGORITHM = "PBKDF2-HMAC-SHA256";
    public static final int ITERATIONS = 20_000;
    public static final int SALT_BYTES = 16;
    public static final int HASH_BYTES = 32;

    private static final Pattern PIN = Pattern.compile("[0-9]{4}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getEncoder();
    private static final Base64.Decoder B64D = Base64.getDecoder();

    /** A salt and hash, base64. */
    public record Hashed(String salt, String hash) {
        @Override
        public String toString() {
            return "Hashed[secrets hidden]";
        }
    }

    private SellerPins() {
    }

    /** True for exactly 4 ASCII digits. */
    public static boolean valid(String pin) {
        return pin != null && PIN.matcher(pin).matches();
    }

    /** Hashes a 4-digit PIN with a new salt. */
    public static Hashed hash(String pin) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return new Hashed(B64.encodeToString(salt), B64.encodeToString(SecretHash.pbkdf2(pin, salt, ITERATIONS)));
    }

    /** What the phone does: true when {@code pin} gives {@code hash} with {@code salt}. */
    public static boolean matches(String pin, String salt, String hash) {
        if (!valid(pin) || !isBase64(salt, SALT_BYTES) || !isBase64(hash, HASH_BYTES)) {
            return false;
        }
        return MessageDigest.isEqual(B64D.decode(hash), SecretHash.pbkdf2(pin, B64D.decode(salt), ITERATIONS));
    }

    /** True when {@code value} is standard base64 (padded) of exactly {@code bytes} bytes. */
    public static boolean isBase64(String value, int bytes) {
        if (value == null || value.length() != 4 * ((bytes + 2) / 3)) {
            return false;
        }
        try {
            return B64D.decode(value).length == bytes;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
