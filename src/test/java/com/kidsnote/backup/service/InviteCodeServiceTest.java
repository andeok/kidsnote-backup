package com.kidsnote.backup.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.repository.InviteCodeRepository;
import com.kidsnote.backup.repository.InviteCodeRepository.InviteCodeRow;
import com.kidsnote.backup.web.ApiException;

/**
 * Unit test for {@link InviteCodeService#deleteUnusedInviteCode}: the atomic
 * {@code deleteUnusedById} decides success; on failure the follow-up
 * {@code findById} only distinguishes 404 (missing) from 409 (already used).
 * The plaintext code is never part of any exception message.
 */
class InviteCodeServiceTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00.000Z");

    private final InviteCodeRepository repository = mock(InviteCodeRepository.class);
    private final InviteCodeService service = new InviteCodeService(repository, Clock.fixed(NOW, java.time.ZoneOffset.UTC));

    @Test
    void deleteUnusedInviteCodeSucceedsWhenAtomicDeleteWins() {
        when(repository.deleteUnusedById(7L)).thenReturn(true);

        assertThatCode(() -> service.deleteUnusedInviteCode(7L)).doesNotThrowAnyException();
        verify(repository, never()).findById(anyLong());
    }

    @Test
    void deleteUnusedInviteCodeThrows404WhenIdDoesNotExist() {
        when(repository.deleteUnusedById(9L)).thenReturn(false);
        when(repository.findById(9L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deleteUnusedInviteCode(9L))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getCode()).isEqualTo("INVITE_CODE_NOT_FOUND");
                    assertThat(e.getMessage()).doesNotContain("any-plaintext");
                });
    }

    @Test
    void deleteUnusedInviteCodeThrows409WhenCodeAlreadyUsed() {
        InviteCode used = new InviteCode("USED-PLAINTEXT-CODE", 1L, 42L, null, NOW);
        when(repository.deleteUnusedById(5L)).thenReturn(false);
        when(repository.findById(5L)).thenReturn(Optional.of(new InviteCodeRow(5L, used)));

        assertThatThrownBy(() -> service.deleteUnusedInviteCode(5L))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getCode()).isEqualTo("INVITE_CODE_ALREADY_USED");
                    // SECURITY: the plaintext code must never leak into the message
                    assertThat(e.getMessage()).doesNotContain("USED-PLAINTEXT-CODE");
                });
    }

    @Test
    void deleteUnusedInviteCodeFallsBackTo404WhenRowVanishedConcurrently() {
        // unused row that the atomic DELETE could not remove (e.g. raced away) -> treated as missing
        InviteCode unused = new InviteCode("RACE-PLAINTEXT-CODE", 1L, null, null, NOW);
        when(repository.deleteUnusedById(6L)).thenReturn(false);
        when(repository.findById(6L)).thenReturn(Optional.of(new InviteCodeRow(6L, unused)));

        assertThatThrownBy(() -> service.deleteUnusedInviteCode(6L))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getCode()).isEqualTo("INVITE_CODE_NOT_FOUND");
                    assertThat(e.getMessage()).doesNotContain("RACE-PLAINTEXT-CODE");
                });
    }

    @Test
    void listInviteCodesWithIdDelegatesToRepository() {
        InviteCodeRow row = new InviteCodeRow(3L, new InviteCode("LIST-PLAINTEXT-CODE", 1L, null, null, NOW));
        when(repository.findAllWithIdOrderByCreatedAtDesc()).thenReturn(List.of(row));

        assertThat(service.listInviteCodesWithId()).containsExactly(row);
    }
}
