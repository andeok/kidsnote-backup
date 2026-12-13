package com.kidsnote.backup.web;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.repository.SubscriptionRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.service.BackupBatchService;
import com.kidsnote.backup.service.SourceManagementService;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /api/sources/{sourceId}/backup}: user self-service manual
 * backup of ONE owned ACTIVE source. The batch service is a Mockito bean, so
 * no collection/delivery runs and no external network is touched; the tests
 * verify the controller/service contract (ownership, status, subscription,
 * cooldown, shared batch lock, sinceDate KST conversion, auth + CSRF).
 */
class SourceManualBackupApiTest extends WebIntegrationTestSupport {

    private static final String PASS_A = "pass-a-123";
    private static final String PASS_B = "pass-b-123";

    @MockitoBean
    private BackupBatchService backupBatchService;

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private KidsnoteSourceRepository sourceRepository;
    @Autowired
    private DeliveryTargetRepository targetRepository;
    @Autowired
    private SubscriptionRepository subscriptionRepository;
    @Autowired
    private SourceManagementService sourceManagementService;

    private User userA;
    private User userB;

    @BeforeEach
    void resetState() {
        jdbcTemplate.update("DELETE FROM delivery_jobs");
        jdbcTemplate.update("DELETE FROM subscriptions");
        jdbcTemplate.update("DELETE FROM collected_photos");
        jdbcTemplate.update("DELETE FROM delivery_targets");
        jdbcTemplate.update("DELETE FROM kidsnote_sources");
        jdbcTemplate.update("DELETE FROM invite_codes");
        jdbcTemplate.update("DELETE FROM users");
        userA = userRepository.insert(new User(0, "mb-user-a", passwordEncoder.encode(PASS_A), UserRole.USER, null, null));
        userB = userRepository.insert(new User(0, "mb-user-b", passwordEncoder.encode(PASS_B), UserRole.USER, null, null));
        // The cooldown map lives in the singleton service for the whole context: reset per test.
        Map<?, ?> cooldowns = (Map<?, ?>) ReflectionTestUtils.getField(sourceManagementService, "lastManualTriggerBySource");
        cooldowns.clear();
        reset(backupBatchService);
        when(backupBatchService.triggerManualSourceRunAsync(anyLong(), any())).thenReturn(true);
    }

    private KidsnoteSource insertSource(User owner, SourceStatus status) {
        return sourceRepository.insert(new KidsnoteSource(0, owner.userId(), "our kid", "enc-child", "enc-session",
                status, null, Instant.now()));
    }

    private void subscribeTarget(User owner, KidsnoteSource source, boolean enabled) {
        DeliveryTarget target = targetRepository.insert(new DeliveryTarget(0, owner.userId(), "outbox",
                ChannelType.SFTP_OUTBOX, "enc-config", TargetStatus.ACTIVE, Instant.now()));
        subscriptionRepository.upsert(source.sourceId(), target.targetId(), enabled);
    }

    private KidsnoteSource readySource(User owner) {
        KidsnoteSource source = insertSource(owner, SourceStatus.ACTIVE);
        subscribeTarget(owner, source, true);
        return source;
    }

    private String url(KidsnoteSource source) {
        return "/api/sources/" + source.sourceId() + "/backup";
    }

    @Test
    void ownerWithoutBodyGets202AndIncrementalRun() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource source = readySource(userA);

        mockMvc.perform(withAuth(post(url(source)), a))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
        verify(backupBatchService).triggerManualSourceRunAsync(eq(source.sourceId()), isNull());
    }

    @Test
    void ownerWithSinceDateGets202AndKstMidnightInstant() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource source = readySource(userA);

        mockMvc.perform(withAuth(post(url(source)), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sinceDate", "2026-04-01"))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
        Instant expected = LocalDate.of(2026, 4, 1).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
        // 2026-04-01 00:00 KST == 2026-03-31T15:00:00Z
        org.assertj.core.api.Assertions.assertThat(expected).isEqualTo(Instant.parse("2026-03-31T15:00:00Z"));
        verify(backupBatchService).triggerManualSourceRunAsync(source.sourceId(), expected);
    }

    @Test
    void otherUsersSourceGets403SourceNotOwned() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource foreign = readySource(userB);

        mockMvc.perform(withAuth(post(url(foreign)), a))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SOURCE_NOT_OWNED"));
        verify(backupBatchService, never()).triggerManualSourceRunAsync(anyLong(), any());
    }

    @Test
    void missingSourceGets404() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        mockMvc.perform(withAuth(post("/api/sources/999999/backup"), a))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOURCE_NOT_FOUND"));
    }

    @Test
    void expiredOrPausedSourceGets409SourceNotActive() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        for (SourceStatus status : new SourceStatus[] {SourceStatus.EXPIRED, SourceStatus.PAUSED}) {
            KidsnoteSource source = insertSource(userA, status);
            subscribeTarget(userA, source, true);
            mockMvc.perform(withAuth(post(url(source)), a))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("SOURCE_NOT_ACTIVE"))
                    .andExpect(jsonPath("$.message").value("활성 상태인 연동만 수동 백업을 실행할 수 있습니다"));
        }
        verify(backupBatchService, never()).triggerManualSourceRunAsync(anyLong(), any());
    }

    @Test
    void noEnabledSubscriptionGets400NoEnabledTargets() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource bare = insertSource(userA, SourceStatus.ACTIVE);
        mockMvc.perform(withAuth(post(url(bare)), a))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NO_ENABLED_TARGETS"));

        KidsnoteSource disabledOnly = insertSource(userA, SourceStatus.ACTIVE);
        subscribeTarget(userA, disabledOnly, false);
        mockMvc.perform(withAuth(post(url(disabledOnly)), a))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NO_ENABLED_TARGETS"))
                .andExpect(jsonPath("$.message").value("연결된 백업 채널이 없습니다. 먼저 백업 채널과 구독을 연결해 주세요"));
        verify(backupBatchService, never()).triggerManualSourceRunAsync(anyLong(), any());
    }

    @Test
    void secondRequestWithinCooldownGets429BackupCooldown() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource source = readySource(userA);
        KidsnoteSource other = readySource(userA);

        mockMvc.perform(withAuth(post(url(source)), a)).andExpect(status().isAccepted());
        mockMvc.perform(withAuth(post(url(source)), a))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("BACKUP_COOLDOWN"))
                .andExpect(jsonPath("$.message").value("최근에 수동 백업을 실행했습니다. 잠시 후 다시 시도해 주세요"));
        verify(backupBatchService, times(1)).triggerManualSourceRunAsync(eq(source.sourceId()), any());

        // The cooldown is per source: another source of the same user is not blocked.
        mockMvc.perform(withAuth(post(url(other)), a)).andExpect(status().isAccepted());
    }

    @Test
    void batchAlreadyRunningGets409AndDoesNotConsumeCooldown() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource source = readySource(userA);

        when(backupBatchService.triggerManualSourceRunAsync(anyLong(), any())).thenReturn(false);
        mockMvc.perform(withAuth(post(url(source)), a))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BATCH_ALREADY_RUNNING"));

        // The rejected run did NOT record a cooldown: the retry starts immediately.
        when(backupBatchService.triggerManualSourceRunAsync(anyLong(), any())).thenReturn(true);
        mockMvc.perform(withAuth(post(url(source)), a))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    @Test
    void malformedSinceDateGets400InvalidSinceDate() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource source = readySource(userA);
        for (String bad : new String[] {"2026/04/01", "2026-13-01", "not-a-date"}) {
            mockMvc.perform(withAuth(post(url(source)), a)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("sinceDate", bad))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_SINCE_DATE"))
                    .andExpect(jsonPath("$.message").value("수집 시작일은 YYYY-MM-DD 형식이어야 합니다"));
        }
        verify(backupBatchService, never()).triggerManualSourceRunAsync(anyLong(), any());
    }

    @Test
    void unauthenticatedGets401() throws Exception {
        KidsnoteSource source = readySource(userA);
        Csrf csrf = fetchCsrf();
        mockMvc.perform(post(url(source))
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken()))
                .andExpect(status().isUnauthorized());
        verify(backupBatchService, never()).triggerManualSourceRunAsync(anyLong(), any());
    }

    @Test
    void missingCsrfGets403() throws Exception {
        LoginSession a = login("mb-user-a", PASS_A);
        KidsnoteSource source = readySource(userA);
        clearInvocations(backupBatchService);
        mockMvc.perform(post(url(source)).session(a.session()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        verify(backupBatchService, never()).triggerManualSourceRunAsync(anyLong(), any());
    }
}
