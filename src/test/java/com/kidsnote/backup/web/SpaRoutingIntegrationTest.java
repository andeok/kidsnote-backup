package com.kidsnote.backup.web;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 5 SPA integration: the React build (packaged under
 * {@code classpath:/static/}) is served for the client routes, while
 * {@code /api/**}, {@code /actuator/**} and missing static assets keep their
 * own (JSON / 404) behavior — they must NEVER receive {@code index.html}.
 *
 * <p>The test classpath ships a minimal {@code static/index.html} (and a
 * {@code static/test-asset.txt}) so these tests do not depend on a frontend
 * build; in the packaged jar the real {@code frontend/dist} output is bound
 * to the same {@code classpath:/static/} location.</p>
 */
class SpaRoutingIntegrationTest extends WebIntegrationTestSupport {

    private static final String ADMIN_USER = "spa-admin";
    private static final String ADMIN_PASS = "spa-admin-pass-123";

    @DynamicPropertySource
    static void bootstrapAdminProperties(DynamicPropertyRegistry registry) {
        registry.add("app.bootstrap-admin.username", () -> ADMIN_USER);
        registry.add("app.bootstrap-admin.password", () -> ADMIN_PASS);
    }

    @Test
    void spaRoutesAreServedAsIndexHtmlWithXsrfCookieForAnonymousUsers() throws Exception {
        for (String route : List.of("/", "/login", "/signup", "/sources", "/targets", "/admin")) {
            // MockMvc records the forward instead of following it (a real servlet
            // container would dispatch /index.html and write the SPA shell).
            MvcResult result = mockMvc.perform(get(route))
                    .andExpect(status().isOk())
                    .andExpect(forwardedUrl("/index.html"))
                    .andReturn();
            assertThat(result.getResponse().getCookie("XSRF-TOKEN"))
                    .as("GET %s must still issue the XSRF-TOKEN cookie", route)
                    .isNotNull();
        }
    }

    @Test
    void indexHtmlResourceItselfIsServedFromTheStaticLocation() throws Exception {
        // The forward target must really exist under classpath:/static/.
        MvcResult result = mockMvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).contains("id=\"root\"");
    }

    @Test
    void existingStaticAssetsAreServedDirectly() throws Exception {
        mockMvc.perform(get("/test-asset.txt"))
                .andExpect(status().isOk())
                .andExpect(content().string("static-asset-ok\n"));
    }

    @Test
    void unknownApiPathReturnsJson401WhenAnonymousAndJson404WhenAuthenticated() throws Exception {
        MvcResult anonymous = mockMvc.perform(get("/api/nonexistent"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andReturn();
        assertThat(anonymous.getResponse().getContentAsString()).doesNotContain("id=\"root\"");

        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        MvcResult authenticated = mockMvc.perform(withSession(get("/api/nonexistent"), admin))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andReturn();
        assertThat(authenticated.getResponse().getContentAsString()).doesNotContain("id=\"root\"");
    }

    @Test
    void actuatorHealthStillReturnsBareUpJson() throws Exception {
        MvcResult health = mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andReturn();
        assertThat(health.getResponse().getContentAsString())
                .contains("\"status\":\"UP\"")
                .doesNotContain("id=\"root\"");
    }

    @Test
    void missingStaticAssetReturns404NotIndexHtml() throws Exception {
        for (String asset : List.of("/assets/does-not-exist.js", "/missing.css", "/favicon.ico")) {
            MvcResult result = mockMvc.perform(get(asset))
                    .andExpect(status().isNotFound())
                    .andReturn();
            assertThat(result.getResponse().getContentAsString())
                    .as("GET %s must be a plain 404, never index.html", asset)
                    .doesNotContain("id=\"root\"");
        }
    }

    @Test
    void spaRoutesAreAlsoServedForAuthenticatedUsers() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        for (String route : List.of("/", "/sources", "/targets", "/admin")) {
            mockMvc.perform(withSession(get(route), admin))
                    .andExpect(status().isOk())
                    .andExpect(forwardedUrl("/index.html"));
        }
    }
}
