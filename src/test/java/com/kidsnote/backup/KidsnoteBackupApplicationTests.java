package com.kidsnote.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.kidsnote.backup.config.CryptoConfig;
import com.kidsnote.backup.config.CryptoProperties;
import com.kidsnote.backup.util.CryptoException;
import com.kidsnote.backup.util.CryptoService;

/**
 * Spring Boot 컨텍스트 통합 로드 테스트: 임시 파일 DB + 테스트용 32바이트
 * Base64 마스터 키를 주입해 컨텍스트가 뜨고, 스키마/PRAGMA/CryptoService가
 * 모두 동작하는지 확인한다. 아울러 마스터 키가 유효하지 않으면 컨텍스트가
 * 기동 단계에서 CryptoException으로 즉시 실패하는지 검증한다 (P0-3).
 */
@SpringBootTest
class KidsnoteBackupApplicationTests {

    /** Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef"). Not a production key. */
    private static final String TEST_MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("app.sqlite.path", () -> tempDir.resolve("context-test.db").toString());
        registry.add("app.crypto.master-key", () -> TEST_MASTER_KEY);
        // Phase 3: never let a @Scheduled batch fire during tests.
        registry.add("app.backup.scheduling-enabled", () -> "false");
    }

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CryptoService cryptoService;

    @Test
    void contextLoadsWithSchemaPragmasAndCryptoService() throws Exception {
        Set<String> tables = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT name FROM sqlite_master WHERE type = 'table'", String.class));
        assertTrue(tables.containsAll(Set.of("users", "invite_codes", "kidsnote_sources", "delivery_targets",
                "subscriptions", "collected_photos", "delivery_jobs")), "7개 테이블이 생성되어야 한다: " + tables);

        try (Connection c = dataSource.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA journal_mode")) {
            assertTrue(rs.next());
            assertEquals("wal", rs.getString(1), "Spring이 관리하는 DataSource도 WAL 모드여야 한다");
        }
        try (Connection c = dataSource.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA foreign_keys")) {
            assertTrue(rs.next());
            assertEquals("1", rs.getString(1), "foreign_keys가 모든 커넥션에서 ON이어야 한다");
        }

        String plaintext = "컨텍스트 테스트용 세션 값";
        String token = cryptoService.encrypt(plaintext);
        assertEquals(plaintext, cryptoService.decrypt(token));
    }

    /** P0-3: 마스터 키가 빈 값이거나 잘못된 Base64 / 16바이트 키면 컨텍스트가 CryptoException으로 즉시 실패해야 한다. */
    @Test
    void contextFailsFastWhenMasterKeyIsMissingOrInvalid() {
        String invalidBase64Key = "!!!민감-키-원문!!!";
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        String[] badKeys = {"", invalidBase64Key, shortKey};

        for (String badKey : badKeys) {
            new ApplicationContextRunner()
                    .withUserConfiguration(CryptoConfig.class)
                    .withBean(CryptoProperties.class, () -> {
                        CryptoProperties props = new CryptoProperties();
                        props.setMasterKey(badKey);
                        return props;
                    })
                    .run(context -> {
                        assertThat(context).hasFailed();
                        Throwable failure = context.getStartupFailure();
                        assertNotNull(failure,
                                "유효하지 않은 마스터 키로는 컨텍스트 기동이 실패해야 한다 (len=" + badKey.length() + ")");
                        assertTrue(hasCause(failure, CryptoException.class),
                                "실패 cause 체인에 CryptoException이 포함되어야 한다");
                        // 키 원문이 예외 메시지 anywhere에 노출되면 안 된다
                        Throwable current = failure;
                        while (current != null) {
                            if (current.getMessage() != null && !badKey.isEmpty()) {
                                assertFalse(current.getMessage().contains(badKey),
                                        "예외 메시지에 마스터 키 원문이 노출됨: " + current.getClass().getSimpleName());
                            }
                            current = current.getCause();
                        }
                    });
        }
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        Throwable current = throwable;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
