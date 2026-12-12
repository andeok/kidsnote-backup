package com.kidsnote.backup.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/**
 * Security tests for the immutable domain model (AGENTS.md 1.1):
 * sensitive fields must never appear in {@code toString()}, and
 * {@link KidsnoteSource} must not even have kidsnote credential components.
 */
class DomainMaskingTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00.123Z");

    private static List<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }

    @Test
    void enumValuesMatchSchemaCheckConstraintsExactly() {
        assertEquals(List.of("ADMIN", "USER"), names(UserRole.values()));
        assertEquals(List.of("ACTIVE", "EXPIRED", "PAUSED"), names(SourceStatus.values()));
        assertEquals(List.of("SFTP_OUTBOX", "NAVER_MYBOX", "ONEDRIVE", "GOOGLE_DRIVE", "TELEGRAM"),
                names(ChannelType.values()));
        assertEquals(List.of("ACTIVE", "AUTH_FAILED", "QUOTA_FULL", "PAUSED"), names(TargetStatus.values()));
        assertEquals(List.of("PENDING", "SUCCESS", "FAILED", "EXPIRED"), names(DeliveryJobStatus.values()));
    }

    @Test
    void enumDbValueRoundTripsAndUnknownValuesFailFast() {
        for (UserRole role : UserRole.values()) {
            assertEquals(role, UserRole.fromDb(role.dbValue()));
        }
        for (SourceStatus status : SourceStatus.values()) {
            assertEquals(status, SourceStatus.fromDb(status.dbValue()));
        }
        for (ChannelType type : ChannelType.values()) {
            assertEquals(type, ChannelType.fromDb(type.dbValue()));
        }
        for (TargetStatus status : TargetStatus.values()) {
            assertEquals(status, TargetStatus.fromDb(status.dbValue()));
        }
        for (DeliveryJobStatus status : DeliveryJobStatus.values()) {
            assertEquals(status, DeliveryJobStatus.fromDb(status.dbValue()));
        }
        assertThrows(IllegalArgumentException.class, () -> UserRole.fromDb("SUPERUSER"));
        assertThrows(IllegalArgumentException.class, () -> DeliveryJobStatus.fromDb("BOGUS"));
    }

    /** P2-11 / P1-9: fromDb(null) and unknown values fail fast, and the message never echoes the input. */
    @Test
    void enumFromDbRejectsNullAndUnknownValuesWithoutEchoingInput() {
        List<java.util.function.Function<String, ?>> parsers = List.of(
                UserRole::fromDb, SourceStatus::fromDb, ChannelType::fromDb,
                TargetStatus::fromDb, DeliveryJobStatus::fromDb);
        for (var parser : parsers) {
            assertThrows(IllegalArgumentException.class, () -> parser.apply(null),
                    parser + " must reject null");
            String bogus = "SECRET-BOGUS-VALUE-" + System.identityHashCode(parser);
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> parser.apply(bogus));
            assertTrue(ex.getMessage() == null || !ex.getMessage().contains(bogus),
                    "exception message must not echo the (possibly sensitive) input value");
        }
    }

    @Test
    void domainTypesAreImmutableRecords() {
        assertTrue(User.class.isRecord());
        assertTrue(InviteCode.class.isRecord());
        assertTrue(KidsnoteSource.class.isRecord());
        assertTrue(DeliveryTarget.class.isRecord());
        assertTrue(Subscription.class.isRecord());
        assertTrue(CollectedPhoto.class.isRecord());
        assertTrue(DeliveryJob.class.isRecord());
    }

    @Test
    void userToStringMasksPasswordHashAndWebhookSecret() {
        String passwordHash = "$2a$10$SECRET-BCRYPT-HASH-VALUE-0123456789";
        String webhook = "https://hooks.example.com/services/SECRET/WEBHOOK/TOKEN";
        User user = new User(7, "alice", passwordHash, UserRole.ADMIN, webhook, NOW);

        String rendered = user.toString();
        assertFalse(rendered.contains(passwordHash), "passwordHash must be masked in toString()");
        assertFalse(rendered.contains(webhook), "alert_webhook_url may embed a secret token and must be masked");
        assertTrue(rendered.contains("passwordHash=***"), "masked placeholder expected: " + rendered);
        assertTrue(rendered.contains("alice"), "non-sensitive fields stay readable: " + rendered);
        assertTrue(rendered.contains("ADMIN"));
    }

    @Test
    void kidsnoteSourceToStringMasksEncryptedFields() {
        String encChild = "v1:enc-CHILD-ID-SECRET-payload";
        String encSession = "v1:enc-SESSION-ID-SECRET-payload";
        KidsnoteSource source = new KidsnoteSource(
                3, 1, "our kid", encChild, encSession, SourceStatus.ACTIVE, NOW, NOW);

        String rendered = source.toString();
        assertFalse(rendered.contains(encChild), "encryptedChildId must be masked in toString()");
        assertFalse(rendered.contains(encSession), "encryptedSessionId must be masked in toString()");
        assertTrue(rendered.contains("encryptedChildId=***"), rendered);
        assertTrue(rendered.contains("encryptedSessionId=***"), rendered);
        assertTrue(rendered.contains("our kid"), "label is not sensitive");
    }

    @Test
    void kidsnoteSourceHasNoCredentialComponents() {
        Set<String> componentNames = Arrays.stream(KidsnoteSource.class.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toSet());
        for (String name : componentNames) {
            String lower = name.toLowerCase(Locale.ROOT);
            assertFalse(lower.contains("username") || lower.contains("email") || lower.contains("password"),
                    "KidsnoteSource must not have a kidsnote credential component: " + name);
        }
    }

    @Test
    void deliveryTargetToStringMasksEncryptedConfigJson() {
        String encConfig = "v1:enc-CONFIG-WITH-PAT-SECRET-payload";
        DeliveryTarget target = new DeliveryTarget(
                5, 1, "husband pixel", ChannelType.SFTP_OUTBOX, encConfig, TargetStatus.ACTIVE, NOW);

        String rendered = target.toString();
        assertFalse(rendered.contains(encConfig), "encryptedConfigJson must be masked in toString()");
        assertTrue(rendered.contains("encryptedConfigJson=***"), rendered);
        assertTrue(rendered.contains("SFTP_OUTBOX"));
    }

    @Test
    void inviteCodeToStringMasksCode() {
        String code = "INVITE-SECRET-CODE-ABC123";
        InviteCode invite = new InviteCode(code, 1, null, NOW.plusSeconds(86_400), NOW);

        String rendered = invite.toString();
        assertFalse(rendered.contains(code), "invite code is a bearer credential and must be masked");
        assertTrue(rendered.contains("code=***"), rendered);
    }

    @Test
    void deliveryJobToStringMasksLastError() {
        String lastError = "upload failed for https://api.example.com/?token=SECRET-PAT-123";
        DeliveryJob job = new DeliveryJob(
                9, 3, 5, DeliveryJobStatus.FAILED, 2, NOW, lastError, NOW);

        String rendered = job.toString();
        assertFalse(rendered.contains(lastError), "lastError may embed tokens/URLs and must be masked");
        assertFalse(rendered.contains("SECRET-PAT-123"), rendered);
        assertTrue(rendered.contains("lastError=***"), rendered);
        assertTrue(rendered.contains("FAILED"));
    }
}
