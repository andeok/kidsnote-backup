package com.kidsnote.backup.web;

import java.time.Clock;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit test for the admin batch trigger: when the async trigger cannot grab the
 * running-lock (a batch is already in progress) the endpoint must answer
 * {@code 409 Conflict}.
 */
class AdminControllerTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void batchAlreadyRunningReturns409Conflict() {
        BackupBatchService batchService = mock(BackupBatchService.class);
        when(batchService.triggerManualRunAsync()).thenReturn(false);
        AdminController controller = new AdminController(null, batchService, Clock.systemUTC());

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(1L, "admin", "hash", UserRole.ADMIN),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

        assertThatThrownBy(controller::runBatch)
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getCode()).isEqualTo("BATCH_ALREADY_RUNNING");
                });
    }

    @Test
    void batchTriggerAcceptedReturns202() {
        BackupBatchService batchService = mock(BackupBatchService.class);
        when(batchService.triggerManualRunAsync()).thenReturn(true);
        AdminController controller = new AdminController(null, batchService, Clock.systemUTC());

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(1L, "admin", "hash", UserRole.ADMIN),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

        var response = controller.runBatch();
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo("STARTED");
    }
}
