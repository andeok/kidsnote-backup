package com.kidsnote.backup.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.service.WebhookAlertService.AlertProvider;
import com.kidsnote.backup.service.WebhookAlertService.AlertWebhookStatus;
import com.kidsnote.backup.service.WebhookAlertService.AlertWebhookTestResult;
import com.kidsnote.backup.service.WebhookAlertService.ResolvedWebhook;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.web.ApiException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link WebhookAlertService} against a LOCAL {@link HttpServer}
 * stub — zero external network calls:
 * provider auto-detection (host lower-cased) and per-provider JSON payload
 * formats, AES-256-GCM encryption at rest (no plaintext/token in the DB),
 * SSRF guard on save AND on dispatch (169.254.169.254 / 127.0.0.1 blocked when
 * {@code allowLocalUrls=false}), Redirect.NEVER (a 302 is never followed),
 * non-2xx → 502, no token leakage in exceptions or logs, and full isolation of
 * the batch notifications {@code notifySourceExpired} / {@code notifyTargetFailed}.
 */
class WebhookAlertServiceTest extends ServiceTestSupport {

    private static final String TOKEN = "123456789/SECRET-TOKEN-abcdef";
    private static final String DISCORD_URL = "https://discord.com/api/webhooks/" + TOKEN;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private HttpServer server;
    private String base;
    private WebhookAlertService service;

    private final AtomicInteger hits = new AtomicInteger();
    private final List<String> methods = new CopyOnWriteArrayList<>();
    private final List<String> cookieHeaders = new CopyOnWriteArrayList<>();
    private final List<String> queries = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private volatile int stubStatus = 200;
    private volatile String stubLocation = null;

    @BeforeEach
    void setUpStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            methods.add(exchange.getRequestMethod());
            cookieHeaders.add(exchange.getRequestHeaders().getFirst("Cookie"));
            queries.add(exchange.getRequestURI().getRawQuery());
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (stubLocation != null) {
                exchange.getResponseHeaders().add("Location", stubLocation);
            }
            respond(exchange, stubStatus);
        });
        server.start();

        properties.setAllowLocalUrls(true); // local stub only
        service = newService();
    }

    @AfterEach
    void tearDownStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    private WebhookAlertService newService() {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        return new WebhookAlertService(userRepository, cryptoService, properties, client, objectMapper);
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }

    // ---------- provider detection ----------

    @Test
    void detectProviderMapsHostsAndPathsCaseInsensitively() {
        assertEquals(AlertProvider.DISCORD,
                WebhookAlertService.detectProvider(URI.create("https://discord.com/api/webhooks/123/abc")));
        assertEquals(AlertProvider.DISCORD,
                WebhookAlertService.detectProvider(URI.create("https://DISCORDAPP.COM/api/webhooks/123/abc")));
        assertEquals(AlertProvider.DISCORD,
                WebhookAlertService.detectProvider(URI.create("https://ptb.discord.com/api/webhooks/1/t")));
        assertEquals(AlertProvider.SLACK,
                WebhookAlertService.detectProvider(URI.create("https://hooks.slack.com/services/T00/B00/xxx")));
        assertEquals(AlertProvider.SLACK,
                WebhookAlertService.detectProvider(URI.create("https://HOOKS.SLACK-GOV.COM/services/T/B/X")));
        assertEquals(AlertProvider.TELEGRAM,
                WebhookAlertService.detectProvider(
                        URI.create("https://api.telegram.org/bot123:ABC/sendMessage?chat_id=42")));
        assertEquals(AlertProvider.TELEGRAM,
                WebhookAlertService.detectProvider(
                        URI.create("https://API.TELEGRAM.ORG/bot999/sendMessage")));
        // telegram host but no /bot path or no /sendMessage -> generic
        assertEquals(AlertProvider.GENERIC,
                WebhookAlertService.detectProvider(URI.create("https://api.telegram.org/bot123/getMe")));
        assertEquals(AlertProvider.GENERIC,
                WebhookAlertService.detectProvider(URI.create("https://api.telegram.org/sendMessage")));
        // discord host without the webhook path -> generic
        assertEquals(AlertProvider.GENERIC,
                WebhookAlertService.detectProvider(URI.create("https://discord.com/channels/@me")));
        assertEquals(AlertProvider.GENERIC,
                WebhookAlertService.detectProvider(URI.create("https://example.com/hook")));
    }

    // ---------- payload formats ----------

    @Test
    void buildBodyUsesProviderSpecificJsonFormats() throws Exception {
        JsonNode discord = objectMapper.readTree(service.buildBody(AlertProvider.DISCORD, "TEST", "hello"));
        assertEquals("hello", discord.get("content").asText());
        assertNull(discord.get("text"));

        JsonNode slack = objectMapper.readTree(service.buildBody(AlertProvider.SLACK, "TEST", "hello"));
        assertEquals("hello", slack.get("text").asText());
        assertNull(slack.get("content"));

        JsonNode telegram = objectMapper.readTree(service.buildBody(AlertProvider.TELEGRAM, "TEST", "hello"));
        assertEquals("hello", telegram.get("text").asText());

        JsonNode generic = objectMapper.readTree(service.buildBody(AlertProvider.GENERIC, "SOURCE_EXPIRED", "hello"));
        assertEquals("SOURCE_EXPIRED", generic.get("event").asText());
        assertEquals("hello", generic.get("message").asText());
        assertEquals("hello", generic.get("text").asText());
        assertEquals("hello", generic.get("content").asText());
    }

    @Test
    void dispatchPostsProviderPayloadToFullUriKeepingQueryAndNeverSendsCookies() throws Exception {
        URI uri = URI.create(base + "/bot123/sendMessage?chat_id=42");
        service.dispatch(new ResolvedWebhook(uri, AlertProvider.TELEGRAM), "TEST", "ping");

        assertEquals(1, hits.get());
        assertEquals("POST", methods.get(0));
        assertNull(cookieHeaders.get(0), "no Cookie header may ever be attached to a webhook call");
        assertEquals("chat_id=42", queries.get(0), "the Telegram chat_id query must be preserved");
        JsonNode body = objectMapper.readTree(bodies.get(0));
        assertEquals("ping", body.get("text").asText());
    }

    // ---------- save / status / encryption at rest ----------

    @Test
    void updateWebhookUrlStoresOnlyAesGcmCiphertextAndStatusExposesNoPlaintext() {
        User user = insertUser("w1");

        AlertWebhookStatus status = service.updateWebhookUrl(user.userId(), DISCORD_URL);
        assertTrue(status.configured());
        assertEquals(AlertProvider.DISCORD, status.provider());

        String stored = userRepository.findById(user.userId()).orElseThrow().alertWebhookUrl();
        assertNotEquals(DISCORD_URL, stored);
        assertTrue(stored.startsWith("v1:"), "stored value must be the v1 AES-256-GCM format");
        assertFalse(stored.contains(TOKEN), "ciphertext must not contain the plaintext token");
        // and it round-trips back to the exact plaintext
        assertEquals(DISCORD_URL, CryptoContexts.decrypt(cryptoService, stored));

        // getStatus never exposes the URL
        AlertWebhookStatus read = service.getStatus(user.userId());
        assertTrue(read.configured());
        assertEquals(AlertProvider.DISCORD, read.provider());
        assertFalse(read.toString().contains(TOKEN));
    }

    @Test
    void blankWebhookUrlClearsTheSetting() {
        User user = insertUser("w2");
        service.updateWebhookUrl(user.userId(), DISCORD_URL);
        assertTrue(service.getStatus(user.userId()).configured());

        AlertWebhookStatus cleared = service.updateWebhookUrl(user.userId(), "   ");
        assertFalse(cleared.configured());
        assertNull(cleared.provider());
        assertNull(userRepository.findById(user.userId()).orElseThrow().alertWebhookUrl());
        assertFalse(service.getStatus(user.userId()).configured());
    }

    @Test
    void unconfiguredUserReportsNotConfigured() {
        User user = insertUser("w3");
        AlertWebhookStatus status = service.getStatus(user.userId());
        assertFalse(status.configured());
        assertNull(status.provider());

        ApiException e = assertThrows(ApiException.class, () -> service.sendTestAlert(user.userId()));
        assertEquals(400, e.getStatus().value());
        assertEquals("ALERT_WEBHOOK_NOT_CONFIGURED", e.getCode());
    }

    // ---------- SSRF guard ----------

    @Test
    void ssrfGuardRejectsMetadataAndLoopbackUrlsOnSaveWithoutEchoingTheUrl() {
        User user = insertUser("w4");
        properties.setAllowLocalUrls(false); // production default

        for (String evil : List.of(
                "http://169.254.169.254/latest/meta-data",
                "http://127.0.0.1:8080/hook",
                "https://127.0.0.1/hook",
                "http://[::1]/hook",
                "ftp://example.com/hook")) {
            ApiException e = assertThrows(ApiException.class,
                    () -> service.updateWebhookUrl(user.userId(), evil));
            assertEquals(400, e.getStatus().value());
            assertEquals("INVALID_WEBHOOK_URL", e.getCode());
            assertFalse(e.getMessage().contains(evil), "exception must not echo the URL");
            assertFalse(e.getMessage().contains("169.254.169.254"));
        }
        // nothing was stored
        assertNull(userRepository.findById(user.userId()).orElseThrow().alertWebhookUrl());
        assertFalse(service.getStatus(user.userId()).configured());
    }

    @Test
    void malformedUrlIsRejectedWith400AndNoEcho() {
        User user = insertUser("w5");
        ApiException e = assertThrows(ApiException.class,
                () -> service.updateWebhookUrl(user.userId(), "not a url at all ::"));
        assertEquals(400, e.getStatus().value());
        assertEquals("INVALID_WEBHOOK_URL", e.getCode());
        assertFalse(e.getMessage().contains("not a url"));
    }

    @Test
    void ssrfGuardIsAppliedAgainAtDispatchTime() {
        User user = insertUser("w6");
        String localHook = base + "/hook/secret-token-777";
        service.updateWebhookUrl(user.userId(), localHook); // allowed while allowLocalUrls=true

        properties.setAllowLocalUrls(false); // simulate production tightening
        ApiException e = assertThrows(ApiException.class, () -> service.sendTestAlert(user.userId()));
        assertEquals(400, e.getStatus().value());
        assertEquals("INVALID_WEBHOOK_URL", e.getCode());
        assertFalse(e.getMessage().contains("secret-token-777"));
        assertEquals(0, hits.get(), "the request must never leave the process when the guard fails");
    }

    // ---------- dispatch behaviour ----------

    @Test
    void sendTestAlertPostsGenericPayloadToLocalStubAndReturnsSent() throws Exception {
        User user = insertUser("w7");
        String hook = base + "/generic/" + TOKEN;
        service.updateWebhookUrl(user.userId(), hook);

        AlertWebhookTestResult result = service.sendTestAlert(user.userId());
        assertEquals("SENT", result.status());
        assertEquals(AlertProvider.GENERIC, result.provider());

        assertEquals(1, hits.get());
        assertEquals("POST", methods.get(0));
        assertNull(cookieHeaders.get(0));
        JsonNode body = objectMapper.readTree(bodies.get(0));
        assertEquals("TEST", body.get("event").asText());
        assertTrue(body.get("message").asText().contains("테스트 알림"));
        assertEquals(body.get("message").asText(), body.get("text").asText());
        assertEquals(body.get("message").asText(), body.get("content").asText());
        assertFalse(bodies.get(0).contains(TOKEN), "payload must not contain the webhook token");
    }

    @Test
    void redirectIsNeverFollowedAndNon2xxMapsTo502WithoutLeakingTheUrl() {
        User user = insertUser("w8");
        String hook = base + "/hook/" + TOKEN;
        service.updateWebhookUrl(user.userId(), hook);

        stubStatus = 302;
        stubLocation = base + "/elsewhere";
        ApiException redirect = assertThrows(ApiException.class, () -> service.sendTestAlert(user.userId()));
        assertEquals(502, redirect.getStatus().value());
        assertEquals("ALERT_WEBHOOK_FAILED", redirect.getCode());
        assertFalse(redirect.getMessage().contains(TOKEN));
        assertEquals(1, hits.get(), "Redirect.NEVER: the 302 target must not be requested");

        stubStatus = 500;
        stubLocation = null;
        ApiException serverError = assertThrows(ApiException.class, () -> service.sendTestAlert(user.userId()));
        assertEquals(502, serverError.getStatus().value());
        assertEquals("ALERT_WEBHOOK_FAILED", serverError.getCode());
        assertFalse(serverError.getMessage().contains(TOKEN));
        assertEquals(2, hits.get());
    }

    // ---------- batch notifications: full isolation ----------

    @Test
    void notifySourceExpiredSendsSanitizedMessageAndNeverPropagatesFailures() {
        User user = insertUser("w9");

        // no webhook configured -> complete no-op
        assertDoesNotThrow(() -> service.notifySourceExpired(user.userId(), "우리 아이"));
        assertEquals(0, hits.get());

        service.updateWebhookUrl(user.userId(), base + "/hook/" + TOKEN);

        // dispatch works -> message content is the non-sensitive expiry notice
        service.notifySourceExpired(user.userId(), "우리 아이");
        assertEquals(1, hits.get());
        assertTrue(bodies.get(0).contains("세션이 만료되었습니다"));
        assertTrue(bodies.get(0).contains("우리 아이"));
        assertFalse(bodies.get(0).contains(TOKEN));

        // dispatch fails (500) -> still no exception
        stubStatus = 500;
        assertDoesNotThrow(() -> service.notifySourceExpired(user.userId(), "우리 아이"));
        assertEquals(2, hits.get());

        // unreachable server -> still no exception
        server.stop(0);
        server = null;
        assertDoesNotThrow(() -> service.notifySourceExpired(user.userId(), "우리 아이"));
    }

    @Test
    void notifyTargetFailedSendsChannelAndStatusAndNeverPropagatesFailures() {
        User user = insertUser("w10");
        service.updateWebhookUrl(user.userId(), base + "/hook/" + TOKEN);

        service.notifyTargetFailed(user.userId(), "아내 MYBOX", "NAVER_MYBOX", TargetStatus.AUTH_FAILED);
        assertEquals(1, hits.get());
        assertTrue(bodies.get(0).contains("아내 MYBOX"));
        assertTrue(bodies.get(0).contains("NAVER_MYBOX"));
        assertTrue(bodies.get(0).contains("AUTH_FAILED"));
        assertTrue(bodies.get(0).contains("TARGET_FAILED"));
        assertFalse(bodies.get(0).contains(TOKEN));

        stubStatus = 503;
        assertDoesNotThrow(
                () -> service.notifyTargetFailed(user.userId(), "l", "SFTP_OUTBOX", TargetStatus.QUOTA_FULL));
        assertEquals(2, hits.get());
    }

    // ---------- batch notifications: backup completed / outbox drained ----------

    /** Captures dispatches without any network: records provider/event/message. */
    private static final class CapturingAlertService extends WebhookAlertService {
        final List<AlertProvider> providers = new CopyOnWriteArrayList<>();
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> messages = new CopyOnWriteArrayList<>();

        CapturingAlertService(UserRepository userRepository, CryptoService cryptoService, BackupProperties properties) {
            super(userRepository, cryptoService, properties,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                    new ObjectMapper());
        }

        @Override
        void dispatch(ResolvedWebhook webhook, String eventType, String message) {
            providers.add(webhook.provider());
            events.add(eventType);
            messages.add(message);
        }
    }

    /** Stores an encrypted webhook URL directly (bypasses the save-time SSRF guard on purpose). */
    private void storeWebhook(User user, String url) {
        userRepository.updateAlertWebhookUrl(user.userId(), CryptoContexts.encrypt(cryptoService, url));
    }

    @Test
    void notifyBackupCompletedAndOutboxDrainedUseProviderSpecificPayloadsAndExactMessages() throws Exception {
        CapturingAlertService capturing = new CapturingAlertService(userRepository, cryptoService, properties);
        User user = insertUser("b1");
        record Case(String url, AlertProvider provider) {
        }
        List<Case> cases = List.of(
                new Case("https://discord.com/api/webhooks/123/SECRET-A", AlertProvider.DISCORD),
                new Case("https://hooks.slack.com/services/T00/B00/SECRET-B", AlertProvider.SLACK),
                new Case("https://api.telegram.org/bot123:ABC/sendMessage?chat_id=42", AlertProvider.TELEGRAM),
                new Case("https://hooks.example.com/SECRET-C", AlertProvider.GENERIC));

        for (Case c : cases) {
            storeWebhook(user, c.url());
            capturing.notifyBackupCompleted(user.userId(), "우리 아이 앨범", 4);
            capturing.notifyOutboxDrained(user.userId(), "집 NAS", 9);
        }

        assertEquals(8, capturing.events.size());
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            String backupMsg = capturing.messages.get(i * 2);
            String drainMsg = capturing.messages.get(i * 2 + 1);

            assertEquals(c.provider(), capturing.providers.get(i * 2));
            assertEquals("BACKUP_COMPLETED", capturing.events.get(i * 2));
            assertEquals("[키즈노트 백업] 새 사진 4장 백업이 완료되었습니다 (우리 아이 앨범).", backupMsg);
            assertEquals("OUTBOX_DRAINED", capturing.events.get(i * 2 + 1));
            assertEquals("[키즈노트 백업] 기기 동기화가 완료되어 Outbox가 비워졌습니다 (채널: 집 NAS, 동기화 파일: 9장).", drainMsg);

            // provider-specific JSON payload carries the message in the right field
            JsonNode backupBody = objectMapper.readTree(
                    capturing.buildBody(c.provider(), capturing.events.get(i * 2), backupMsg));
            switch (c.provider()) {
                case DISCORD -> {
                    assertEquals(backupMsg, backupBody.get("content").asText());
                    assertNull(backupBody.get("text"));
                }
                case SLACK, TELEGRAM -> {
                    assertEquals(backupMsg, backupBody.get("text").asText());
                    assertNull(backupBody.get("content"));
                }
                case GENERIC -> {
                    assertEquals("BACKUP_COMPLETED", backupBody.get("event").asText());
                    assertEquals(backupMsg, backupBody.get("message").asText());
                    assertEquals(backupMsg, backupBody.get("text").asText());
                    assertEquals(backupMsg, backupBody.get("content").asText());
                }
            }
            // the webhook URL token must never leak into the message
            assertFalse(backupMsg.contains("SECRET"));
            assertFalse(drainMsg.contains("SECRET"));
        }
    }

    @Test
    void notifyBackupCompletedSanitizesControlCharsAndCapsLabelAt60Chars() {
        CapturingAlertService capturing = new CapturingAlertService(userRepository, cryptoService, properties);
        User user = insertUser("b2");
        storeWebhook(user, "https://discord.com/api/webhooks/1/T");

        String longLabel = "라벨".repeat(50) + "\n\r\t"; // 100 chars + control chars
        capturing.notifyBackupCompleted(user.userId(), longLabel, 1);
        assertEquals(1, capturing.messages.size());
        String msg = capturing.messages.get(0);
        assertFalse(msg.contains("\n"), "control chars must be stripped");
        // safeLabel caps the cleaned label at 60 chars ("라벨" x 30)
        assertEquals("[키즈노트 백업] 새 사진 1장 백업이 완료되었습니다 (" + "라벨".repeat(30) + ").", msg);

        capturing.notifyBackupCompleted(user.userId(), null, 2);
        assertTrue(capturing.messages.get(1).contains("(미지정)"), "blank label falls back to 미지정");
    }

    @Test
    void notifyMethodsAreNoOpWithoutWebhookOrWithNonPositiveCounts() {
        CapturingAlertService capturing = new CapturingAlertService(userRepository, cryptoService, properties);
        User user = insertUser("b3");

        // no webhook configured -> complete no-op
        capturing.notifyBackupCompleted(user.userId(), "l", 5);
        capturing.notifyOutboxDrained(user.userId(), "t", 5);
        assertTrue(capturing.events.isEmpty());

        storeWebhook(user, "https://discord.com/api/webhooks/1/T");
        // non-positive counts never send, even with a configured webhook
        capturing.notifyBackupCompleted(user.userId(), "l", 0);
        capturing.notifyBackupCompleted(user.userId(), "l", -3);
        capturing.notifyOutboxDrained(user.userId(), "t", 0);
        capturing.notifyOutboxDrained(user.userId(), "t", -1);
        assertTrue(capturing.events.isEmpty());
    }

    @Test
    void notifyMethodsNeverPropagateDispatchFailures() {
        WebhookAlertService throwing = new WebhookAlertService(userRepository, cryptoService, properties,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), objectMapper) {
            @Override
            void dispatch(ResolvedWebhook webhook, String eventType, String message) {
                throw new IllegalStateException("boom");
            }
        };
        User user = insertUser("b4");
        storeWebhook(user, "https://discord.com/api/webhooks/1/T");

        assertDoesNotThrow(() -> throwing.notifyBackupCompleted(user.userId(), "l", 3));
        assertDoesNotThrow(() -> throwing.notifyOutboxDrained(user.userId(), "t", 3));
    }

    @Test
    void notifyBackupCompletedAndOutboxDrainedAgainstStubSendAndIsolateFailures() {
        User user = insertUser("b5");

        // no webhook configured -> no HTTP call, no exception
        assertDoesNotThrow(() -> service.notifyBackupCompleted(user.userId(), "l", 3));
        assertDoesNotThrow(() -> service.notifyOutboxDrained(user.userId(), "t", 3));
        assertEquals(0, hits.get());

        service.updateWebhookUrl(user.userId(), base + "/hook/" + TOKEN);

        service.notifyBackupCompleted(user.userId(), "우리 아이", 3);
        assertEquals(1, hits.get());
        assertTrue(bodies.get(0).contains("BACKUP_COMPLETED"));
        assertTrue(bodies.get(0).contains("새 사진 3장 백업이 완료되었습니다"));
        assertTrue(bodies.get(0).contains("우리 아이"));
        assertFalse(bodies.get(0).contains(TOKEN));

        service.notifyOutboxDrained(user.userId(), "내 NAS", 7);
        assertEquals(2, hits.get());
        assertTrue(bodies.get(1).contains("OUTBOX_DRAINED"));
        assertTrue(bodies.get(1).contains("기기 동기화가 완료되어 Outbox가 비워졌습니다"));
        assertTrue(bodies.get(1).contains("내 NAS"));
        assertTrue(bodies.get(1).contains("동기화 파일: 7장"));
        assertFalse(bodies.get(1).contains(TOKEN));

        // non-positive counts -> no HTTP call even with a configured webhook
        service.notifyBackupCompleted(user.userId(), "l", 0);
        service.notifyOutboxDrained(user.userId(), "t", -1);
        assertEquals(2, hits.get());

        // dispatch failure (500) -> still no exception
        stubStatus = 500;
        assertDoesNotThrow(() -> service.notifyBackupCompleted(user.userId(), "l", 2));
        assertDoesNotThrow(() -> service.notifyOutboxDrained(user.userId(), "t", 2));
        assertEquals(4, hits.get());

        // unreachable server -> still no exception
        server.stop(0);
        server = null;
        assertDoesNotThrow(() -> service.notifyBackupCompleted(user.userId(), "l", 2));
        assertDoesNotThrow(() -> service.notifyOutboxDrained(user.userId(), "t", 2));
    }

    @Test
    void notifyBackupNoNewMediaSendsWeekdayHeartbeatWithoutLeakingTokenAndIsolatesFailures() {
        User user = insertUser("b6");
        // no webhook configured -> no-op
        assertDoesNotThrow(() -> service.notifyBackupNoNewMedia(user.userId(), "우리 아이", "15:00"));
        assertEquals(0, hits.get());

        service.updateWebhookUrl(user.userId(), base + "/hook/" + TOKEN);

        service.notifyBackupNoNewMedia(user.userId(), "우리 아이", "15:00");
        assertEquals(1, hits.get());
        assertTrue(bodies.get(0).contains("BACKUP_NO_NEW_MEDIA"));
        assertTrue(bodies.get(0).contains("평일 정기 확인(15:00) 완료: 새로 올라온 사진·동영상이 없습니다 (우리 아이)."));
        assertFalse(bodies.get(0).contains(TOKEN));

        // dispatch failure (500) -> isolated
        stubStatus = 500;
        assertDoesNotThrow(() -> service.notifyBackupNoNewMedia(user.userId(), "우리 아이", "18:00"));
        assertEquals(2, hits.get());
    }

    @Test
    void webhookTokenNeverAppearsInLogsDuringFailures() {
        Logger serviceLogger = (Logger) LoggerFactory.getLogger(WebhookAlertService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serviceLogger.addAppender(appender);
        try {
            User user = insertUser("w11");
            String hook = base + "/hook/LOG-LEAK-TOKEN-999";
            service.updateWebhookUrl(user.userId(), hook);

            stubStatus = 500; // force the isolated WARN path
            service.notifySourceExpired(user.userId(), "우리 아이");
            service.notifyTargetFailed(user.userId(), "t", "SFTP_OUTBOX", TargetStatus.QUOTA_FULL);
            assertThrows(ApiException.class, () -> service.sendTestAlert(user.userId()));

            assertFalse(appender.list.isEmpty(), "failures must produce WARN logs");
            for (ILoggingEvent event : appender.list) {
                assertFalse(event.getFormattedMessage().contains("LOG-LEAK-TOKEN-999"),
                        "log line must not contain the webhook token: " + event.getFormattedMessage());
            }
        } finally {
            serviceLogger.detachAppender(appender);
            appender.stop();
        }
    }
}
