package com.kidsnote.backup.util;

/**
 * AAD contract for {@link CryptoService} (review M-10).
 *
 * <p>Phase 3 encrypts/decrypts ALL sensitive fields ({@code encrypted_child_id},
 * {@code encrypted_session_id}, {@code encrypted_config_json}) through the
 * single-argument {@link CryptoService#encrypt(String)} /
 * {@link CryptoService#decrypt(String)} overloads, i.e. with
 * {@code aad = null}. This keeps full compatibility with the Phase 1/2
 * repositories and their tests (which also use the 1-arg overloads).</p>
 *
 * <p>If Phase 4 introduces per-context AAD (e.g. binding a ciphertext to its
 * column/owner), it must do so CONSISTENTLY for every field and update the
 * Phase 2 integration tests together with this helper — never mix AAD and
 * non-AAD ciphertexts for the same field. Until then, use these helpers so the
 * "aad = null everywhere" rule is explicit at every call site.</p>
 */
public final class CryptoContexts {

    private CryptoContexts() {
    }

    /** Encrypts with {@code aad = null} (the Phase 3-wide contract). */
    public static String encrypt(CryptoService cryptoService, String plaintext) {
        return cryptoService.encrypt(plaintext);
    }

    /** Decrypts with {@code aad = null} (the Phase 3-wide contract). */
    public static String decrypt(CryptoService cryptoService, String token) {
        return cryptoService.decrypt(token);
    }
}
