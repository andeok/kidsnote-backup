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

    public List<InviteCode> listInviteCodes() {
        return inviteCodeRepository.findAllOrderByCreatedAtDesc();
    }
}
