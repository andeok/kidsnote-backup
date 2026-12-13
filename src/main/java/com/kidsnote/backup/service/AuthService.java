package com.kidsnote.backup.service;

import java.time.Clock;
import java.time.Instant;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.InviteCodeRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.web.ApiException;

/**
 * Service-account signup (invite-only). The write itself runs in ONE
 * transaction: the {@code users} insert (BCrypt hash only) and the atomic
 * invite-code consumption either both commit or both roll back, so an invalid
 * / already-used / expired invite code can never leave a half-created account.
 *
 * <p>M-3 hardening: the invite code is pre-checked BEFORE the transaction (an
 * unavailable code fails fast with 400 — no user row, no BCrypt work — which
 * also prevents username enumeration and BCrypt DoS via bogus codes), and the
 * BCrypt hash is computed OUTSIDE the {@code BEGIN IMMEDIATE} write lock.</p>
 */
@Service
public class AuthService {

    private static final String INVITE_UNAVAILABLE = "The invite code is invalid, already used or expired";

    /** Service-account password policy; MUST match {@code SignupRequest.password} ({@code @Size(min = 8, max = 100)}). */
    public static final int PASSWORD_MIN_LENGTH = 8;
    public static final int PASSWORD_MAX_LENGTH = 100;

    private final UserRepository userRepository;
    private final InviteCodeRepository inviteCodeRepository;
    private final PasswordEncoder passwordEncoder;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public AuthService(UserRepository userRepository, InviteCodeRepository inviteCodeRepository,
            PasswordEncoder passwordEncoder, TransactionTemplate transactionTemplate, Clock clock) {
        this.userRepository = userRepository;
        this.inviteCodeRepository = inviteCodeRepository;
        this.passwordEncoder = passwordEncoder;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * @return the persisted USER account
     * @throws ApiException 400 when the invite code is unknown / used / expired (no user created)
     * @throws ApiException 409 when the username is already taken (invite code left unconsumed)
     */
    public User signup(String username, String rawPassword, String inviteCode) {
        Instant now = clock.instant();
        // 1) Pre-check the invite code OUTSIDE the write transaction: fail fast with 400
        //    without touching users or running BCrypt (no enumeration / DoS).
        InviteCode code = inviteCodeRepository.findByCode(inviteCode)
                .orElseThrow(() -> ApiException.badRequest("INVITE_CODE_UNAVAILABLE", INVITE_UNAVAILABLE));
        if (code.usedBy() != null || (code.expiresAt() != null && !code.expiresAt().isAfter(now))) {
            throw ApiException.badRequest("INVITE_CODE_UNAVAILABLE", INVITE_UNAVAILABLE);
        }
        // 2) BCrypt OUTSIDE the BEGIN IMMEDIATE write lock.
        String passwordHash = passwordEncoder.encode(rawPassword);
        // 3) Atomic write: user insert + invite consumption in one transaction.
        return transactionTemplate.execute(status -> {
            if (userRepository.findByUsername(username).isPresent()) {
                throw ApiException.conflict("USERNAME_TAKEN", "The username is already taken");
            }
            User saved;
            try {
                saved = userRepository.insert(new User(0, username, passwordHash, UserRole.USER, null, null));
            } catch (DataIntegrityViolationException e) {
                // UNIQUE(username) race: sqlite code 19 -> DataIntegrityViolationException
                // (sql-error-codes.xml). Re-check and translate to 409; anything else rethrows.
                if (userRepository.findByUsername(username).isPresent()) {
                    throw ApiException.conflict("USERNAME_TAKEN", "The username is already taken");
                }
                throw e;
            }
            if (!inviteCodeRepository.markUsedIfAvailable(inviteCode, saved.userId(), now)) {
                // Rolls back the user insert as well (single transaction).
                throw ApiException.badRequest("INVITE_CODE_UNAVAILABLE", INVITE_UNAVAILABLE);
            }
            return saved;
        });
    }

    /**
     * Changes the service account's own password ({@code users} table only —
     * never a Kidsnote credential). All error messages are static; raw
     * passwords are never logged, echoed or embedded in exceptions.
     *
     * @throws ApiException 400 {@code INVALID_PASSWORD} when the new password violates the signup policy
     * @throws ApiException 404 {@code USER_NOT_FOUND} when the account no longer exists
     * @throws ApiException 400 {@code INVALID_CURRENT_PASSWORD} when the current password does not match
     * @throws ApiException 400 {@code SAME_PASSWORD} when the new password equals the current one
     */
    public void changePassword(long userId, String currentPassword, String newPassword) {
        if (newPassword == null || newPassword.isBlank()
                || newPassword.length() < PASSWORD_MIN_LENGTH || newPassword.length() > PASSWORD_MAX_LENGTH) {
            throw ApiException.badRequest("INVALID_PASSWORD",
                    "The new password must be between 8 and 100 characters");
        }
        User user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "The user was not found"));
        if (currentPassword == null || !passwordEncoder.matches(currentPassword, user.passwordHash())) {
            throw ApiException.badRequest("INVALID_CURRENT_PASSWORD", "현재 비밀번호가 일치하지 않습니다");
        }
        if (currentPassword.equals(newPassword)) {
            throw ApiException.badRequest("SAME_PASSWORD", "새 비밀번호는 현재 비밀번호와 달라야 합니다");
        }
        String newHash = passwordEncoder.encode(newPassword);
        if (userRepository.updatePasswordHash(userId, newHash) != 1) {
            throw ApiException.notFound("USER_NOT_FOUND", "The user was not found");
        }
    }
}
