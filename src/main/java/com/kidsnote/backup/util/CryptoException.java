package com.kidsnote.backup.util;

/**
 * Thrown for any cryptographic failure (invalid key, malformed or tampered
 * ciphertext, decryption failure). Messages must never contain plaintext,
 * key material, session ids, PATs or decrypted config values (AGENTS.md 1.1).
 */
public class CryptoException extends RuntimeException {

    public CryptoException(String message) {
        super(message);
    }

    public CryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}
