package com.kidsnote.backup.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM encryption service (AGENTS.md 1.1, SPEC.md 3.1).
 *
 * <p>Serialization format: {@code v1:<Base64(iv || ciphertext || gcmTag)>}
 * where the IV is a fresh 12-byte (96-bit) value from {@link SecureRandom}
 * on every encryption and the GCM tag is 128 bits. The version prefix
 * (and an optional AAD string) is bound as GCM AAD via
 * {@link Cipher#updateAAD(byte[])}. A {@code null} or empty ({@code ""}) AAD
 * both mean "no additional AAD" and are treated identically.</p>
 *
 * <p>The {@code encrypt(String, String)} / {@code decrypt(String, String)}
 * overloads accept an optional AAD (e.g. column/owner context) that must
 * match exactly on decryption; Phase 2+ can use it to bind ciphertexts to
 * their storage context.</p>
 *
 * <p>Security rules: this class never logs and never puts plaintext, key
 * material, session ids, PATs or decrypted values into {@code toString()} or
 * exception messages. Temporary plaintext/key byte arrays are zeroed after use,
 * and all failure paths raise {@link CryptoException} with a static,
 * non-sensitive message (decoder exceptions are never propagated as causes).</p>
 */
public class CryptoService {

    public static final String VERSION_PREFIX = "v1:";

    private static final String CIPHER_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String KEY_ALGORITHM = "AES";
    private static final int KEY_LENGTH_BYTES = 32;   // AES-256
    private static final int IV_LENGTH_BYTES = 12;      // 96-bit GCM IV
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final int GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8;

    private final SecretKeySpec secretKey;
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * @param masterKeyBase64 Base64-encoded 32-byte master key. Null, blank,
     *                        invalid Base64 or a wrong decoded length all fail
     *                        fast with {@link CryptoException}.
     */
    public CryptoService(String masterKeyBase64) {
        this.secretKey = parseMasterKey(masterKeyBase64);
    }

    /** Encrypts without additional AAD. */
    public String encrypt(String plaintext) {
        return encrypt(plaintext, null);
    }

    /**
     * Encrypts {@code plaintext}, binding the version prefix and the optional
     * {@code aad} as GCM AAD. {@code aad} may be {@code null}; an empty string
     * ({@code ""}) is treated the same as {@code null} (no additional AAD).
     */
    public String encrypt(String plaintext, String aad) {
        if (plaintext == null) {
            throw new CryptoException("Cannot encrypt a null value");
        }
        byte[] plaintextBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] iv = new byte[IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            bindAad(cipher, aad);
            byte[] ciphertextWithTag = cipher.doFinal(plaintextBytes);

            byte[] payload = new byte[IV_LENGTH_BYTES + ciphertextWithTag.length];
            System.arraycopy(iv, 0, payload, 0, IV_LENGTH_BYTES);
            System.arraycopy(ciphertextWithTag, 0, payload, IV_LENGTH_BYTES, ciphertextWithTag.length);

            return VERSION_PREFIX + Base64.getEncoder().encodeToString(payload);
        } catch (GeneralSecurityException e) {
            throw new CryptoException("Encryption failed", e);
        } finally {
            Arrays.fill(plaintextBytes, (byte) 0);
        }
    }

    /** Decrypts a token produced by {@link #encrypt(String)}. */
    public String decrypt(String token) {
        return decrypt(token, null);
    }

    /**
     * Decrypts {@code token}. When the token was created with AAD, the same
     * {@code aad} must be supplied, otherwise GCM tag verification fails.
     * An empty AAD ({@code ""}) is treated the same as {@code null}.
     */
    public String decrypt(String token, String aad) {
        if (token == null || token.isBlank()) {
            throw new CryptoException("Cannot decrypt a null or empty value");
        }
        if (!token.startsWith(VERSION_PREFIX)) {
            throw new CryptoException("Malformed ciphertext: missing version prefix");
        }
        byte[] payload;
        try {
            payload = Base64.getDecoder().decode(token.substring(VERSION_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            // Defensive: never propagate the decoder exception (its message could
            // echo input); raise a static, non-sensitive message without a cause.
            throw new CryptoException("Malformed ciphertext: payload is not valid Base64");
        }
        if (payload.length < IV_LENGTH_BYTES + GCM_TAG_LENGTH_BYTES) {
            throw new CryptoException("Malformed ciphertext: payload too short");
        }
        byte[] iv = Arrays.copyOfRange(payload, 0, IV_LENGTH_BYTES);
        byte[] ciphertextWithTag = Arrays.copyOfRange(payload, IV_LENGTH_BYTES, payload.length);
        byte[] plaintextBytes;
        try {
            Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            bindAad(cipher, aad);
            plaintextBytes = cipher.doFinal(ciphertextWithTag);
        } catch (GeneralSecurityException e) {
            // Covers AEADBadTagException (tampered ciphertext/IV/tag or AAD
            // mismatch) and any key mismatch. JCE messages never contain
            // plaintext, and we wrap them with a static message anyway.
            throw new CryptoException(
                    "Decryption failed: ciphertext is tampered, AAD does not match, or the key does not match", e);
        }
        try {
            return new String(plaintextBytes, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(plaintextBytes, (byte) 0);
        }
    }

    /**
     * Binds the version prefix and, when present, the caller-supplied AAD.
     * Policy: {@code null} and {@code ""} both mean "no additional AAD".
     */
    private static void bindAad(Cipher cipher, String aad) {
        cipher.updateAAD(VERSION_PREFIX.getBytes(StandardCharsets.UTF_8));
        if (aad != null && !aad.isEmpty()) {
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static SecretKeySpec parseMasterKey(String masterKeyBase64) {
        if (masterKeyBase64 == null || masterKeyBase64.isBlank()) {
            throw new CryptoException(
                    "Master key is not configured (set app.crypto.master-key / KIDSNOTE_MASTER_KEY)");
        }
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(masterKeyBase64);
        } catch (IllegalArgumentException e) {
            // Defensive: never propagate the decoder exception or echo the input.
            throw new CryptoException("Master key is not valid Base64");
        }
        try {
            if (keyBytes.length != KEY_LENGTH_BYTES) {
                throw new CryptoException(
                        "Master key must be a Base64-encoded " + KEY_LENGTH_BYTES + "-byte (256-bit) value, got "
                                + keyBytes.length + " bytes");
            }
            // SecretKeySpec clones the array internally, so zeroing afterwards is safe.
            return new SecretKeySpec(keyBytes, KEY_ALGORITHM);
        } finally {
            // Always wipe the decoded key material, including the wrong-length path.
            Arrays.fill(keyBytes, (byte) 0);
        }
    }

    @Override
    public String toString() {
        return "CryptoService[algorithm=" + CIPHER_TRANSFORMATION + ", version=v1, ivBytes=" + IV_LENGTH_BYTES
                + ", tagBits=" + GCM_TAG_LENGTH_BITS + "]";
    }
}
