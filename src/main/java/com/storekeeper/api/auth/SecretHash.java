package com.storekeeper.api.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Hashes for low-entropy secrets (PIN, recovery code) and for high-entropy tokens.
 *
 * <p>PIN and recovery code: the JDK's PBKDF2-HMAC-SHA256, a random 16-byte salt per hash,
 * {@value #ITERATIONS} iterations, stored as {@code pbkdf2-sha256$iterations$salt$hash}
 * (base64). Comparison is constant-time. A 6-digit PIN has only a million values, so the
 * hash alone does not protect it against someone holding the database; the lockout and
 * rate limits protect it online.
 *
 * <p>Refresh tokens are 256 random bits, so a plain SHA-256 is enough and lets the
 * server find a token by its hash.
 */
public final class SecretHash {

    public static final int ITERATIONS = 600_000;
    private static final String PREFIX = "pbkdf2-sha256";
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getDecoder();

    /** Used for unknown phones so a miss costs the same time as a wrong PIN. */
    private static final String DUMMY = hash("000000");

    private SecretHash() {
    }

    public static String hash(String secret) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return PREFIX + "$" + ITERATIONS + "$" + B64.encodeToString(salt) + "$"
                + B64.encodeToString(pbkdf2(secret, salt, ITERATIONS));
    }

    /** True when {@code secret} matches {@code stored}; false for any malformed value. */
    public static boolean matches(String secret, String stored) {
        if (secret == null || stored == null) {
            return false;
        }
        String[] parts = stored.split("\\$");
        if (parts.length != 4 || !parts[0].equals(PREFIX)) {
            return false;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            byte[] salt = B64D.decode(parts[2]);
            byte[] expected = B64D.decode(parts[3]);
            return MessageDigest.isEqual(expected, pbkdf2(secret, salt, iterations));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Spends the same work as {@link #matches} and returns false. */
    public static boolean burn(String secret) {
        matches(secret == null ? "" : secret, DUMMY);
        return false;
    }

    /** SHA-256 of a high-entropy token, base64url. */
    public static String tokenHash(String token) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A new random token of 256 bits, base64url. */
    public static String newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** PBKDF2-HMAC-SHA256 with a 32-byte key; also used by {@link SellerPins}. */
    static byte[] pbkdf2(String secret, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(secret.toCharArray(), salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        } finally {
            spec.clearPassword();
        }
    }
}
