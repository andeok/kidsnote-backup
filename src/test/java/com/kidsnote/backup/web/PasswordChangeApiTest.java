package com.kidsnote.backup.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MvcResult;

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.web.dto.PasswordChangeRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web integration tests for {@code PUT /api/me/password}: service-account
 * password change with session auth + CSRF, static error codes, session-id
 * rotation, and no raw password ever echoed in responses or {@code toString()}.
 */
class PasswordChangeApiTest extends WebIntegrationTestSupport {

    private static final String OLD_PASSWORD = "old-pass-123";
    private static final String NEW_PASSWORD = "brand-new-pass-456";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    void setUpUsers() {
        jdbcTemplate.update("DELETE FROM delivery_jobs");
        jdbcTemplate.update("DELETE FROM subscriptions");
        jdbcTemplate.update("DELETE FROM collected_photos");
        jdbcTemplate.update("DELETE FROM delivery_targets");
        jdbcTemplate.update("DELETE FROM kidsnote_sources");
        jdbcTemplate.update("DELETE FROM invite_codes");
        jdbcTemplate.update("DELETE FROM users");
        userRepository.insert(new User(0, "pw-user", passwordEncoder.encode(OLD_PASSWORD), UserRole.USER, null, null));
        userRepository.insert(new User(0, "pw-other", passwordEncoder.encode("other-pass-123"), UserRole.USER, null,
                null));
    }

    private String body(String current, String next) throws Exception {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("currentPassword", current);
        map.put("newPassword", next);
        return json(map);
    }

    private int loginStatus(String username, String password) throws Exception {
        Csrf csrf = fetchCsrf();
        return mockMvc.perform(post("/api/auth/login")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", username, "password", password))))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void changesPasswordRotatesSessionIdAndOnlyNewPasswordLogsIn() throws Exception {
        LoginSession login = login("pw-user", OLD_PASSWORD);
        String sessionIdBefore = login.session().getId();
        String otherHashBefore = userRepository.findByUsername("pw-other").orElseThrow().passwordHash();

        MvcResult result = mockMvc.perform(withAuth(put("/api/me/password"), login)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(OLD_PASSWORD, NEW_PASSWORD)))
                .andExpect(status().isNoContent())
                .andReturn();
        assertThat(body(result)).isEmpty();
        // session-fixation defense: id rotated, session kept (still authenticated)
        assertThat(login.session().getId()).isNotEqualTo(sessionIdBefore);
        mockMvc.perform(withSession(get("/api/auth/me"), login))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("pw-user"));

        // only a BCrypt hash is stored; other accounts untouched
        String stored = userRepository.findByUsername("pw-user").orElseThrow().passwordHash();
        assertThat(stored).doesNotContain(NEW_PASSWORD);
        assertThat(passwordEncoder.matches(NEW_PASSWORD, stored)).isTrue();
        assertThat(userRepository.findByUsername("pw-other").orElseThrow().passwordHash()).isEqualTo(otherHashBefore);

        assertThat(loginStatus("pw-user", NEW_PASSWORD)).isEqualTo(200);
        assertThat(loginStatus("pw-user", OLD_PASSWORD)).isEqualTo(401);
    }

    @Test
    void wrongCurrentPasswordGets400AndKeepsHash() throws Exception {
        LoginSession login = login("pw-user", OLD_PASSWORD);
        String hashBefore = userRepository.findByUsername("pw-user").orElseThrow().passwordHash();

        MvcResult result = mockMvc.perform(withAuth(put("/api/me/password"), login)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("wrong-pass-999", NEW_PASSWORD)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CURRENT_PASSWORD"))
                .andReturn();
        assertThat(body(result)).doesNotContain("wrong-pass-999").doesNotContain(NEW_PASSWORD);
        assertThat(userRepository.findByUsername("pw-user").orElseThrow().passwordHash()).isEqualTo(hashBefore);
    }

    @Test
    void samePasswordGets400() throws Exception {
        LoginSession login = login("pw-user", OLD_PASSWORD);
        MvcResult result = mockMvc.perform(withAuth(put("/api/me/password"), login)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(OLD_PASSWORD, OLD_PASSWORD)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SAME_PASSWORD"))
                .andReturn();
        assertThat(body(result)).doesNotContain(OLD_PASSWORD);
    }

    @Test
    void policyViolationsGet400() throws Exception {
        LoginSession login = login("pw-user", OLD_PASSWORD);
        // too short (< 8)
        mockMvc.perform(withAuth(put("/api/me/password"), login)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(OLD_PASSWORD, "short7!")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PASSWORD"));
        // too long (> 100)
        mockMvc.perform(withAuth(put("/api/me/password"), login)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(OLD_PASSWORD, "x".repeat(101))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PASSWORD"));
        // blank fields -> bean validation 400
        mockMvc.perform(withAuth(put("/api/me/password"), login)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("", NEW_PASSWORD)))
                .andExpect(status().isBadRequest());
        assertThat(passwordEncoder.matches(OLD_PASSWORD,
                userRepository.findByUsername("pw-user").orElseThrow().passwordHash())).isTrue();
    }

    @Test
    void unauthenticatedGets401() throws Exception {
        Csrf csrf = fetchCsrf();
        mockMvc.perform(put("/api/me/password")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(OLD_PASSWORD, NEW_PASSWORD)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void missingCsrfGets403() throws Exception {
        LoginSession login = login("pw-user", OLD_PASSWORD);
        mockMvc.perform(put("/api/me/password")
                        .session(login.session())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(OLD_PASSWORD, NEW_PASSWORD)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        assertThat(passwordEncoder.matches(OLD_PASSWORD,
                userRepository.findByUsername("pw-user").orElseThrow().passwordHash())).isTrue();
    }

    @Test
    void requestToStringMasksPasswords() {
        String text = new PasswordChangeRequest(OLD_PASSWORD, NEW_PASSWORD).toString();
        assertThat(text).isEqualTo("PasswordChangeRequest[currentPassword=***, newPassword=***]");
        assertThat(text).doesNotContain(OLD_PASSWORD).doesNotContain(NEW_PASSWORD);
    }
}
