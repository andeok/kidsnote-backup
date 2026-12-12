package com.kidsnote.backup.service;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;

import org.springframework.stereotype.Service;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.repository.InviteCodeRepository;
import com.kidsnote.backup.repository.InviteCodeRepository.InviteCodeRow;
import com.kidsnote.backup.web.ApiException;

/**
 * Admin-only invite code management. Codes are 16 bytes from
 * {@link SecureRandom}, Base64URL-encoded without padding (≈128 bits of
 * entropy). The plaintext code is returned to the admin exactly once at
 * creation; afterwards only a masked form is exposed.
 */
@Service
public class InviteCodeService {

    /** Default invite code lifetime when the request omits {@code expiresInHours}. */
    public static final int DEFAULT_EXPIRES_IN_HOURS = 72;

    private static final int CODE_BYTES = 16;

    private final InviteCodeRepository inviteCodeRepository;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Clock clock;

    public InviteCodeService(InviteCodeRepository inviteCodeRepository, Clock clock) {
        this.inviteCodeRepository = inviteCodeRepository;
        this.clock = clock;
    }

    public InviteCode createInviteCode(long adminUserId, Integer expiresInHours) {
        int hours = expiresInHours == null ? DEFAULT_EXPIRES_IN_HOURS : expiresInHours;
        byte[] codeBytes = new byte[CODE_BYTES];
        secureRandom.nextBytes(codeBytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(codeBytes);
        Instant expiresAt = clock.instant().plus(hours, ChronoUnit.HOURS);
        return inviteCodeRepository.insert(new InviteCode(code, adminUserId, null, expiresAt, null));
    }

    /** All invite codes with their opaque rowid, newest first — for the admin list endpoint. */
    public List<InviteCodeRow> listInviteCodesWithId() {
        return inviteCodeRepository.findAllWithIdOrderByCreatedAtDesc();
    }

    /**
     * Deletes (revokes) an unused invite code by its opaque id.
     *
     * <p>The conditional {@code DELETE ... WHERE used_by IS NULL} is the atomic
     * guard: if it deletes nothing, the code is either already used or missing.
     * The follow-up {@code findById} only distinguishes those two cases for the
     * error code — the plaintext code is never put into the exception message
     * (AGENTS.md 1.1: messages are static strings).</p>
     *
     * @throws ApiException 404 {@code INVITE_CODE_NOT_FOUND} when no row has this id
     * @throws ApiException 409 {@code INVITE_CODE_ALREADY_USED} when the code was already consumed
     */
    public void deleteUnusedInviteCode(long id) {
        if (inviteCodeRepository.deleteUnusedById(id)) {
            return;
        }
        InviteCodeRow row = inviteCodeRepository.findById(id).orElse(null);
        if (row != null && row.inviteCode().usedBy() != null) {
            throw ApiException.conflict("INVITE_CODE_ALREADY_USED", "The invite code has already been used");
        }
        throw ApiException.notFound("INVITE_CODE_NOT_FOUND", "The invite code does not exist");
    }
}
