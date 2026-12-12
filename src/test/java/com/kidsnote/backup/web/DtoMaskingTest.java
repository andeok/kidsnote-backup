package com.kidsnote.backup.web;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.security.AuthenticatedUser;
import com.kidsnote.backup.web.dto.AuthResponses.CsrfTokenResponse;
import com.kidsnote.backup.web.dto.InviteCodeCreateRequest;
import com.kidsnote.backup.web.dto.LoginRequest;
import com.kidsnote.backup.web.dto.MiscResponses.InviteCodeCreatedResponse;
import com.kidsnote.backup.web.dto.SignupRequest;
import com.kidsnote.backup.web.dto.SourceCredentialsRequest;
import com.kidsnote.backup.web.dto.SubscriptionUpsertRequest;
import com.kidsnote.backup.web.dto.TargetRequest;

import static org.assertj.core.api.Assertions.assertThat;

// OneDriveToken masking is covered in client.HttpOneDriveApiClientTest.

/**
 * P1-8: every request/response DTO masks its secrets in {@link Object#toString()}
 * (AGENTS.md 1.1), and {@link AuthenticatedUser} erases its BCrypt hash via
 * {@code eraseCredentials()} so it does not linger in the session.
 */
class DtoMaskingTest {

    @Test
    void requestAndResponseDtosMaskSecretsInToString() {
        assertThat(new SignupRequest("user1", "pw-secret-1", "invite-secret-2").toString())
                .doesNotContain("pw-secret-1", "invite-secret-2");
        assertThat(new LoginRequest("user1", "pw-secret-3").toString())
                .doesNotContain("pw-secret-3");
        assertThat(new SourceCredentialsRequest("label", "kn-user-x", "kn-pass-y").toString())
                .doesNotContain("kn-user-x", "kn-pass-y");
        assertThat(new SourceCredentialsRequest.Reauth("kn-user-z", "kn-pass-w").toString())
                .doesNotContain("kn-user-z", "kn-pass-w");
        assertThat(new TargetRequest("label", "NAVER_MYBOX", null, "pat-secret-4", "root-1",
                null, null, null, null).toString())
                .doesNotContain("pat-secret-4");
        assertThat(new TargetRequest("label", "ONEDRIVE", null, null, null,
                "od-client-id-7", "od-secret-8", "od-refresh-9", "Kidsnote").toString())
                .doesNotContain("od-secret-8", "od-refresh-9")
                .contains("oneDriveFolderPath=Kidsnote");
        assertThat(new SubscriptionUpsertRequest(1L, 2L, true).toString())
                .contains("sourceId=1");
        assertThat(new InviteCodeCreateRequest(72).toString()).contains("72");
        assertThat(new CsrfTokenResponse("X-XSRF-TOKEN", "_csrf", "tok-secret-5").toString())
                .doesNotContain("tok-secret-5");
        assertThat(new InviteCodeCreatedResponse("invite-secret-6", null, null).toString())
                .doesNotContain("invite-secret-6");
    }

    @Test
    void authenticatedUserMasksHashAndErasesCredentials() {
        AuthenticatedUser user = new AuthenticatedUser(7L, "user1", "bcrypt-hash-secret", UserRole.ADMIN);
        assertThat(user.toString()).doesNotContain("bcrypt-hash-secret");
        assertThat(user.getPassword()).isEqualTo("bcrypt-hash-secret");
        user.eraseCredentials();
        assertThat(user.getPassword()).isNull();
        assertThat(user.getAuthorities()).extracting("authority").containsExactly("ROLE_ADMIN");
    }
}
