package org.cj.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import org.cj.server.auth.dto.GoogleLoginRequest;
import org.cj.server.auth.service.GoogleTokenVerifier;
import org.cj.server.auth.service.GoogleTokenVerifier.GoogleAccount;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Token-lifecycle integration test: boots the real app (real Postgres, real security filter
 * chain) and drives the auth endpoints over HTTP. Since sign-in is Google-only, tokens are
 * obtained by exchanging a (stubbed) Google ID token; from there we exercise the refresh cookie, rotation,
 * {@code /api/me}, and the removal of the old password endpoints.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AuthIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper om;

    @MockitoBean
    GoogleTokenVerifier googleTokenVerifier;

    @Autowired
    JdbcClient jdbc;

    private String uniqueEmail() {
        return "u-" + UUID.randomUUID() + "@example.com";
    }

    private static final String COOKIE = "tb_refresh";

    /** A finished response: its JSON body and the refresh cookie it set (null if none). */
    private record Answer(JsonNode body, Cookie cookie) {}

    private Answer answer(MvcResult r) throws Exception {
        String json = r.getResponse().getContentAsString();
        return new Answer(json.isEmpty() ? null : om.readTree(json), r.getResponse().getCookie(COOKIE));
    }

    /** Sign in via Google (stubbed verifier). */
    private Answer signIn(String email) throws Exception {
        String token = "tok-" + email;
        when(googleTokenVerifier.verify(token))
                .thenReturn(new GoogleAccount(email, "Ada", null, true));
        return answer(mvc.perform(post("/api/auth/google")
                        .header("X-Client-Id", "tab-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(new GoogleLoginRequest(token))))
                .andExpect(status().isOk())
                .andReturn());
    }

    private String refreshTokenOf(String email) throws Exception {
        return signIn(email).cookie().getValue();
    }

    private ResultActions refresh(String refreshToken) throws Exception {
        return mvc.perform(post("/api/auth/refresh").header("X-Client-Id", "tab-1")
                .cookie(new Cookie(COOKIE, refreshToken)));
    }

    private String refreshed(String refreshToken) throws Exception {
        return answer(refresh(refreshToken).andExpect(status().isOk()).andReturn()).cookie().getValue();
    }

    @Test
    void signInSetsTheRefreshTokenAsACookieScriptsCannotRead() throws Exception {
        String email = uniqueEmail();
        Answer res = signIn(email);

        assertThat(res.body().get("accessToken").asText()).isNotEmpty();
        assertThat(res.body().get("user").get("email").asText()).isEqualTo(email);
        assertThat(res.body().has("refreshToken")).as("refresh token must not be readable by page scripts").isFalse();
        assertThat(res.body().toString().toLowerCase()).doesNotContain("password");

        Cookie c = res.cookie();
        assertThat(c).isNotNull();
        assertThat(c.getValue()).isNotBlank();
        assertThat(c.isHttpOnly()).isTrue();
        assertThat(c.getSecure()).isTrue();
        assertThat(c.getPath()).isEqualTo("/api/auth");
        assertThat(c.getMaxAge()).isEqualTo(7 * 24 * 3600);
        assertThat(c.getAttribute("SameSite")).isEqualTo("Strict");
    }

    @Test
    void accessTokenUnlocksMe() throws Exception {
        String email = uniqueEmail();
        String accessToken = signIn(email).body().get("accessToken").asText();

        mvc.perform(get("/api/me").header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email));
    }

    @Test
    void meRequiresAuthentication() throws Exception {
        mvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void meRejectsGarbageToken() throws Exception {
        mvc.perform(get("/api/me").header("Authorization", "Bearer not-a-real-token"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void refreshWithTheCookieGivesAWorkingAccessTokenAndANewCookie() throws Exception {
        String email = uniqueEmail();
        String first = refreshTokenOf(email);

        Answer res = answer(refresh(first).andExpect(status().isOk()).andReturn());
        assertThat(res.body().has("refreshToken")).isFalse();
        assertThat(res.cookie().getValue()).isNotEqualTo(first);
        assertThat(res.cookie().isHttpOnly()).isTrue();

        mvc.perform(get("/api/me").header("Authorization", "Bearer " + res.body().get("accessToken").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email));
    }

    @Test
    void refreshWithoutTheClientHeaderIsRefused() throws Exception {
        // A form on another site can send a request with cookies, but it cannot add a header.
        String token = refreshTokenOf(uniqueEmail());

        mvc.perform(post("/api/auth/refresh").cookie(new Cookie(COOKIE, token)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/logout").cookie(new Cookie(COOKIE, token)))
                .andExpect(status().isForbidden());
        refreshed(token); // neither attempt touched the session
    }

    @Test
    void refreshWithoutACookieIs401() throws Exception {
        mvc.perform(post("/api/auth/refresh").header("X-Client-Id", "tab-1"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aRefusedRefreshClearsTheCookie() throws Exception {
        Cookie cleared = refresh("not-a-real-token").andExpect(status().isUnauthorized())
                .andReturn().getResponse().getCookie(COOKIE);

        assertThat(cleared).isNotNull();
        assertThat(cleared.getMaxAge()).isZero();
    }

    @Test
    void aRotatedTokenUsedAgainLaterEndsTheWholeSession() throws Exception {
        String email = uniqueEmail();
        String first = refreshTokenOf(email);
        String second = refreshed(first);
        // A minute later, someone presents the token that was already swapped out: a copy was
        // stolen. Refuse it, and end the session it belongs to, the legitimate copy included.
        jdbc.sql("""
                UPDATE refresh_token SET revoked_at = revoked_at - interval '1 minute'
                WHERE revoked_at IS NOT NULL AND user_id = (SELECT id FROM app_user WHERE email = ?)""")
                .param(email).update();

        refresh(first).andExpect(status().isUnauthorized());
        refresh(second).andExpect(status().isUnauthorized());
    }

    @Test
    void twoTabsRefreshingWithTheSameTokenAtOnceBothStaySignedIn() throws Exception {
        String first = refreshTokenOf(uniqueEmail());

        String tabA = refreshed(first);
        String tabB = refreshed(first); // moments later: a race, not a theft

        refreshed(tabA);
        refreshed(tabB);
    }

    @Test
    void logoutEndsTheSessionAndClearsTheCookie() throws Exception {
        String first = refreshTokenOf(uniqueEmail());
        String second = refreshed(first);

        Cookie cleared = mvc.perform(post("/api/auth/logout").header("X-Client-Id", "tab-1")
                        .cookie(new Cookie(COOKIE, second)))
                .andExpect(status().isNoContent())
                .andReturn().getResponse().getCookie(COOKIE);
        assertThat(cleared).isNotNull();
        assertThat(cleared.getMaxAge()).isZero();

        refresh(second).andExpect(status().isUnauthorized());
        refresh(first).andExpect(status().isUnauthorized());
    }

    @Test
    void logoutWithoutACookieIsStill204() throws Exception {
        mvc.perform(post("/api/auth/logout").header("X-Client-Id", "tab-1"))
                .andExpect(status().isNoContent());
    }

    @Test
    void passwordEndpointsAreGone() throws Exception {
        // register/login were removed — the paths no longer map to a handler, so they can never
        // succeed (they issue no token). We assert "not a 2xx" rather than an exact error code.
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.com\",\"password\":\"whatever12\",\"name\":\"x\"}"))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isGreaterThanOrEqualTo(400));
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.com\",\"password\":\"whatever12\"}"))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isGreaterThanOrEqualTo(400));
    }
}
