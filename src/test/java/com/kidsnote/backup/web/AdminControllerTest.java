package com.kidsnote.backup.web;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.security.AuthenticatedUser;
import com.kidsnote.backup.service.BackupBatchService;
import com.kidsnote.backup.web.dto.BatchRunRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test for the admin batch trigger: when the async trigger cannot grab the
 * running-lock (a batch is already in progress) the endpoint must answer
 * {@code 409 Conflict}; the optional {@code sinceDate} body is parsed as a KST
 * start-of-day instant (400 {@code INVALID_SINCE_DATE} on a bad format) and a
 * missing/blank body keeps the legacy incremental trigger.
 */
class AdminControllerTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAsAdmin() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(1L, "admin", "hash", UserRole.ADMIN),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    @Test
    void batchAlreadyRunningReturns409Conflict() {
        BackupBatchService batchService = mock(BackupBatchService.class);
        when(batchService.triggerManualRunAsync((Instant) null)).thenReturn(false);
        AdminController controller = new AdminController(null, batchService, Clock.systemUTC());
        authenticateAsAdmin();

        assertThatThrownBy(() -> controller.runBatch(null))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getCode()).isEqualTo("BATCH_ALREADY_RUNNING");
                });
    }

    @Test
    void batchTriggerAcceptedReturns202() {
        BackupBatchService batchService = mock(BackupBatchService.class);
        when(batchService.triggerManualRunAsync((Instant) null)).thenReturn(true);
        AdminController controller = new AdminController(null, batchService, Clock.systemUTC());
        authenticateAsAdmin();

        var response = controller.runBatch(null);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo("STARTED");
        verify(batchService).triggerManualRunAsync((Instant) null);
    }

    @Test
    void sinceDateIsParsedAsStartOfDayInAsiaSeoul() {
        BackupBatchService batchService = mock(BackupBatchService.class);
        when(batchService.triggerManualRunAsync(any())).thenReturn(true);
        AdminController controller = new AdminController(null, batchService, Clock.systemUTC());
        authenticateAsAdmin();

        // 2026-04-01 00:00:00 Asia/Seoul (UTC+9, no DST) == 2026-03-31T15:00:00Z
        var response = controller.runBatch(new BatchRunRequest("2026-04-01"));

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        verify(batchService).triggerManualRunAsync(Instant.parse("2026-03-31T15:00:00Z"));
    }

    @Test
    void blankSinceDateKeepsLegacyIncrementalTrigger() {
        BackupBatchService batchService = mock(BackupBatchService.class);
        when(batchService.triggerManualRunAsync((Instant) null)).thenReturn(true);
        AdminController controller = new AdminController(null, batchService, Clock.systemUTC());
        authenticateAsAdmin();

        for (BatchRunRequest request : new BatchRunRequest[] {null, new BatchRunRequest(null), new BatchRunRequest("   ")}) {
            var response = controller.runBatch(request);
            assertThat(response.getStatusCode().value()).isEqualTo(202);
        }
        verify(batchService, org.mockito.Mockito.times(3)).triggerManualRunAsync((Instant) null);
        verify(batchService, never()).triggerManualRunAsync(org.mockito.ArgumentMatchers.isNotNull());
    }

    @Test
    void invalidSinceDateReturns400InvalidSinceDateWithStaticMessage() {
        BackupBatchService batchService = mock(BackupBatchService.class);
        AdminController controller = new AdminController(null, batchService, Clock.systemUTC());
        authenticateAsAdmin();

        for (String bad : new String[] {"2026/04/01", "2026-4-1", "not-a-date", "2026-13-01"}) {
            assertThatThrownBy(() -> controller.runBatch(new BatchRunRequest(bad)))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(e.getCode()).isEqualTo("INVALID_SINCE_DATE");
                        assertThat(e.getMessage()).isEqualTo("수집 시작일은 YYYY-MM-DD 형식이어야 합니다");
                        assertThat(e.getMessage()).doesNotContain(bad);
                    });
        }
        verify(batchService, never()).triggerManualRunAsync(any());
    }
}
