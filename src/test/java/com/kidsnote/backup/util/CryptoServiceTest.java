package com.kidsnote.backup.util;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.config.CryptoProperties;

class CryptoServiceTest {

    /** Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef"). Not a production key. */
    private static final String MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private final CryptoService service = new CryptoService(MASTER_KEY);

    private static String randomKey() {
        return Base64.getEncoder().encodeToString(randomBytes(32));
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static String tamper(String token, int payloadIndex) {
        byte[] payload = Base64.getDecoder().decode(token.substring(CryptoService.VERSION_PREFIX.length()));
        payload[payloadIndex] ^= 0x01;
        return CryptoService.VERSION_PREFIX + Base64.getEncoder().encodeToString(payload);
    }

    private static int payloadLength(String token) {
        return Base64.getDecoder().decode(token.substring(CryptoService.VERSION_PREFIX.length())).length;
    }

    private static void assertNoLeak(Throwable throwable, String secret) {
        if (secret == null || secret.isEmpty()) {
            return;
        }
        Throwable current = throwable;
        while (current != null) {
            if (current.getMessage() != null) {
                assertFalse(current.getMessage().contains(secret),
                        "예외 메시지(cause chain 포함)에 민감값이 노출됨: " + current.getClass().getSimpleName());
            }
            current = current.getCause();
        }
    }

    @Test
    void roundTripRestoresKoreanJsonAndEmptyPlaintext() {
        String[] samples = {
                "우리 아이 사진 세션 토큰",
                "{\"sessionid\":\"abc123\",\"child_id\":\"42\",\"note\":\"한글 포함 JSON\"}",
                ""
        };
        for (String plaintext : samples) {
            String token = service.encrypt(plaintext);
            assertTrue(token.startsWith(CryptoService.VERSION_PREFIX), "버전 프리픽스가 있어야 한다");
            assertEquals(plaintext, service.decrypt(token), "복호화 결과가 원본과 일치해야 한다");
        }
    }

    @Test
    void everyEncryptionUsesFreshIvAndCiphertext() {
        String plaintext = "동일 평문 반복 암호화 테스트";
        String first = service.encrypt(plaintext);
        String second = service.encrypt(plaintext);

        assertNotEquals(first, second, "동일 평문도 매번 다른 IV/암호문이 생성되어야 한다 (AGENTS.md 4장 시나리오 #4)");

        byte[] firstPayload = Base64.getDecoder().decode(first.substring(CryptoService.VERSION_PREFIX.length()));
        byte[] secondPayload = Base64.getDecoder().decode(second.substring(CryptoService.VERSION_PREFIX.length()));
        assertEquals(firstPayload.length, secondPayload.length);
        byte[] firstIv = Arrays.copyOfRange(firstPayload, 0, 12);
        byte[] secondIv = Arrays.copyOfRange(secondPayload, 0, 12);
        assertFalse(Arrays.equals(firstIv, secondIv), "매번 새로운 96-bit IV가 생성되어야 한다");

        assertEquals(plaintext, service.decrypt(first));
        assertEquals(plaintext, service.decrypt(second));
    }

    @Test
    void tamperedIvCiphertextOrTagFailsDecryption() {
        String token = service.encrypt("변조 검출 대상 평문");
        int len = payloadLength(token);

        assertThrows(CryptoException.class, () -> service.decrypt(tamper(token, 0)), "IV 변조 시 실패해야 한다");
        assertThrows(CryptoException.class, () -> service.decrypt(tamper(token, 12)), "암호문 변조 시 실패해야 한다");
        assertThrows(CryptoException.class, () -> service.decrypt(tamper(token, len - 1)), "GCM 태그 변조 시 실패해야 한다");
    }

    @Test
    void decryptWithDifferentMasterKeyFails() {
        CryptoService other = new CryptoService(randomKey());
        String token = service.encrypt("다른 키로는 복호화 불가");
        assertThrows(CryptoException.class, () -> other.decrypt(token));
    }

    @Test
    void invalidMasterKeysFailFastWithoutLeakingKeyMaterial() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        String longKey = Base64.getEncoder().encodeToString(new byte[64]);
        String notBase64 = "!!!not-base64!!!";
        String sensitiveKey = "민감-마스터키-원문-$$$";
        String[] invalidKeys = {null, "", "   ", notBase64, shortKey, longKey, sensitiveKey};
        for (String key : invalidKeys) {
            CryptoException ex = assertThrows(CryptoException.class, () -> new CryptoService(key),
                    "잘못된 마스터 키는 생성 시 실패해야 한다: " + (key == null ? "null" : "len=" + key.length()));
            assertNoLeak(ex, key);
        }
    }

    /** P2-6: 키 경계 길이(24B/31B/33B) 거부, 32B 허용. */
    @Test
    void masterKeyBoundaryLengthsAreEnforced() {
        for (int length : new int[]{24, 31, 33}) {
            String key = Base64.getEncoder().encodeToString(new byte[length]);
            assertThrows(CryptoException.class, () -> new CryptoService(key), length + "바이트 키는 거부되어야 한다");
        }
        assertDoesNotThrow(() -> new CryptoService(MASTER_KEY), "32바이트 키는 허용되어야 한다");
    }

    @Test
    void malformedTokensAndNullInputFailSafely() {
        assertThrows(CryptoException.class, () -> service.decrypt(null));
        assertThrows(CryptoException.class, () -> service.decrypt(""));
        assertThrows(CryptoException.class, () -> service.decrypt("   "));
        assertThrows(CryptoException.class, () -> service.decrypt("no-version-prefix"));
        assertThrows(CryptoException.class, () -> service.decrypt("v2:AAAA"));
        assertThrows(CryptoException.class, () -> service.decrypt("v1:!!!not-base64!!!"));
        String tooShort = CryptoService.VERSION_PREFIX + Base64.getEncoder().encodeToString(new byte[10]);
        assertThrows(CryptoException.class, () -> service.decrypt(tooShort));
        assertThrows(CryptoException.class, () -> service.encrypt(null));
    }

    /** P2-6: 페이로드 경계 길이 - v1:, 27B는 거부, 28B 랜덤은 길이 통과 but GCM 태그 검증 실패. */
    @Test
    void payloadBoundaryLengthsAreHandledSafely() {
        assertThrows(CryptoException.class, () -> service.decrypt("v1:"));
        String payload27 = CryptoService.VERSION_PREFIX + Base64.getEncoder().encodeToString(randomBytes(27));
        assertThrows(CryptoException.class, () -> service.decrypt(payload27), "27바이트 페이로드는 너무 짧아야 한다");
        // 28바이트(IV 12 + 태그 16)는 길이상 통과하지만 태그 검증에서 실패해야 한다
        String payload28 = CryptoService.VERSION_PREFIX + Base64.getEncoder().encodeToString(randomBytes(28));
        assertThrows(CryptoException.class, () -> service.decrypt(payload28));
    }

    /** P2-6: 민감 문자열이 포함된 잘못된 토큰/키 입력 시 예외 메시지와 전체 cause 체인에 노출 없음. */
    @Test
    void sensitiveStringsNeverLeakThroughExceptions() {
        String sensitiveToken = "v1:민감토큰원문!!!";
        CryptoException badToken = assertThrows(CryptoException.class, () -> service.decrypt(sensitiveToken));
        assertNoLeak(badToken, "민감토큰원문");

        String sensitiveKey = "시크릿-키-값-12345";
        CryptoException badKey = assertThrows(CryptoException.class, () -> new CryptoService(sensitiveKey));
        assertNoLeak(badKey, sensitiveKey);

        String secret = "sessionid=SUPER-SECRET-VALUE-123";
        String token = service.encrypt(secret);
        CryptoException tampered = assertThrows(CryptoException.class,
                () -> service.decrypt(tamper(token, payloadLength(token) - 1)));
        assertNoLeak(tampered, secret);
        assertNoLeak(tampered, MASTER_KEY);

        CryptoException wrongKey = assertThrows(CryptoException.class,
                () -> new CryptoService(randomKey()).decrypt(token));
        assertNoLeak(wrongKey, secret);
        assertNoLeak(wrongKey, MASTER_KEY);
    }

    @Test
    void toStringAndExceptionMessagesNeverLeakSecrets() {
        String secret = "sessionid=SUPER-SECRET-VALUE-123";
        String token = service.encrypt(secret);

        assertFalse(service.toString().contains(secret), "toString()에 평문이 노출되면 안 된다");
        assertFalse(service.toString().contains(MASTER_KEY), "toString()에 마스터 키가 노출되면 안 된다");
        assertFalse(token.contains(secret), "토큰에 평문이 그대로 들어가면 안 된다");
    }

    /** P1-5: CryptoProperties.toString()에 masterKey 원문이 노출되지 않아야 한다. */
    @Test
    void cryptoPropertiesToStringMasksMasterKey() {
        CryptoProperties props = new CryptoProperties();
        props.setMasterKey(MASTER_KEY);
        String rendered = props.toString();
        assertFalse(rendered.contains(MASTER_KEY), "toString()에 마스터 키 원문이 노출되면 안 된다");

        props.setMasterKey("another-secret-key-value");
        assertFalse(props.toString().contains("another-secret-key-value"));

        props.setMasterKey(null);
        assertTrue(props.toString().contains("<unset>"), "null 키는 <unset>으로 표시되어야 한다");
        props.setMasterKey("   ");
        assertTrue(props.toString().contains("<unset>"), "공백 키도 <unset>으로 표시되어야 한다");
    }

    /** P2-6: AAD 바인딩 - 동일 AAD 성공, 다른 AAD/누락 실패. */
    @Test
    void aadBindingRoundTripAndMismatch() {
        String plaintext = "AAD 바인딩 평문";
        String aad = "owner=alice,column=encrypted_session_id";

        String token = service.encrypt(plaintext, aad);
        assertEquals(plaintext, service.decrypt(token, aad), "동일 AAD로는 복호화 성공해야 한다");

        assertThrows(CryptoException.class, () -> service.decrypt(token, "owner=bob,column=encrypted_session_id"),
                "다른 AAD로는 GCM 태그 검증에 실패해야 한다");
        assertThrows(CryptoException.class, () -> service.decrypt(token),
                "AAD로 암호화한 토큰을 AAD 없이 복호화하면 실패해야 한다");
        assertThrows(CryptoException.class, () -> service.decrypt(service.encrypt(plaintext), aad),
                "AAD 없이 암호화한 토큰을 AAD로 복호화하면 실패해야 한다");
        // AAD 없는 암복호화는 기존대로 동작
        assertEquals(plaintext, service.decrypt(service.encrypt(plaintext)));
    }

    /** aad = "" 는 aad = null 과 동일하게 "추가 AAD 없음"으로 취급되어야 한다. */
    @Test
    void emptyAadBehavesLikeNullAad() {
        String plaintext = "빈 AAD 경계 테스트";
        String withEmpty = service.encrypt(plaintext, "");
        String withNull = service.encrypt(plaintext, null);
        String without = service.encrypt(plaintext);

        // "" / null / 생략은 서로 동치여야 한다
        assertEquals(plaintext, service.decrypt(withEmpty));
        assertEquals(plaintext, service.decrypt(withEmpty, ""));
        assertEquals(plaintext, service.decrypt(withEmpty, null));
        assertEquals(plaintext, service.decrypt(withNull, ""));
        assertEquals(plaintext, service.decrypt(without, ""));

        // 비어있지 않은 AAD로는 실패해야 한다
        assertThrows(CryptoException.class, () -> service.decrypt(withEmpty, "owner=alice"));
        assertThrows(CryptoException.class, () -> service.decrypt(withNull, "x"));
    }

    /** P2-6: 4바이트 이모지와 16KB 이상 대용량 JSON 왕복. */
    @Test
    void emojiAndLargeJsonRoundTrip() {
        String emoji = "😀🎈🍎"; // 4바이트 UTF-8 문자 포함
        assertEquals(4, "😀".getBytes(StandardCharsets.UTF_8).length);
        assertEquals(emoji, service.decrypt(service.encrypt(emoji)));

        StringBuilder sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 2000; i++) {
            sb.append("{\"id\":").append(i).append(",\"desc\":\"사진 설명 😀\"},");
        }
        sb.append("]}");
        String bigJson = sb.toString();
        assertTrue(bigJson.getBytes(StandardCharsets.UTF_8).length > 16 * 1024, "16KB 이상이어야 한다");
        assertEquals(bigJson, service.decrypt(service.encrypt(bigJson)));
    }

    /** P2-6: 멀티스레드 동시 암복호화 - IV 중복 없음 + 전건 왕복 일치. */
    @Test
    void concurrentEncryptionProducesUniqueIvsAndCorrectRoundTrips() throws Exception {
        int threads = 8;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Set<String> ivs = ConcurrentHashMap.newKeySet();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        String plaintext = "thread-" + Thread.currentThread().threadId() + "-" + i;
                        String token = service.encrypt(plaintext);
                        byte[] payload = Base64.getDecoder()
                                .decode(token.substring(CryptoService.VERSION_PREFIX.length()));
                        ivs.add(Base64.getEncoder().encodeToString(Arrays.copyOfRange(payload, 0, 12)));
                        assertEquals(plaintext, service.decrypt(token));
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(threads * perThread, ivs.size(), "모든 암호화가 중복 없는 고유 IV를 사용해야 한다");
    }
}
