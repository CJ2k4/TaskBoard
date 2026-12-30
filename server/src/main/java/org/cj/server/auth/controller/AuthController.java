package org.cj.server.auth.controller;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import org.cj.server.auth.dto.AuthResponse;
import org.cj.server.auth.dto.GoogleLoginRequest;
import org.cj.server.auth.entity.User;
import org.cj.server.auth.security.RefreshCookie;
import org.cj.server.auth.service.AuthService;
import org.cj.server.auth.service.JwtService;
import org.cj.server.auth.service.RefreshTokenService;
import org.cj.server.common.exception.ForbiddenException;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

/**
 * Public auth endpoints under {@code /api/auth/**}, which {@code SecurityConfig} leaves open:
 * you can't present a token before you have one. Sign-in is Google-only. {@code /google} and
 * {@code /refresh} answer with the user and an access token, and set the refresh token as an
 * httpOnly cookie ({@link RefreshCookie}); {@code /logout} ends the session and clears it.
 *
 * <p>All three require the {@code X-Client-Id} header the app sends on every call. A form or
 * link on another site can make the browser send a request, but not add a header, so this keeps
 * other sites from signing someone in, refreshing, or signing them out (CSRF).
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String CLIENT_HEADER = "X-Client-Id";

    private final AuthService authService;
    private final JwtService jwtService;
    private final RefreshTokenService refreshTokens;
    private final RefreshCookie cookie;

    public AuthController(AuthService authService, JwtService jwtService, RefreshTokenService refreshTokens,
                          RefreshCookie cookie) {
        this.authService = authService;
        this.jwtService = jwtService;
        this.refreshTokens = refreshTokens;
        this.cookie = cookie;
    }

    /** Sign in with a Google ID token: 200 with the user, or 401 on an invalid token. */
    @PostMapping("/google")
    public AuthResponse google(@RequestHeader(value = CLIENT_HEADER, required = false) String client,
                               @Valid @RequestBody GoogleLoginRequest req, HttpServletResponse res) {
        requireApp(client);
        User user = authService.authenticateWithGoogle(req.idToken());
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.set(refreshTokens.issue(user.getId())));
        return AuthResponse.of(user, jwtService.issueAccessToken(user));
    }

    /**
     * Swap the cookie's refresh token for a new one plus a fresh access token. 401 for anything
     * that isn't a live refresh token (see {@link RefreshTokenService#rotate}); the cookie is
     * cleared then, so the browser stops sending a dead token.
     */
    @PostMapping("/refresh")
    public AuthResponse refresh(@RequestHeader(value = CLIENT_HEADER, required = false) String client,
                                @CookieValue(value = RefreshCookie.NAME, required = false) String token,
                                HttpServletResponse res) {
        requireApp(client);
        RefreshTokenService.Rotation rotation;
        try {
            if (token == null || token.isBlank()) {
                throw new BadCredentialsException("Not signed in");
            }
            rotation = refreshTokens.rotate(token);
        } catch (BadCredentialsException ex) {
            res.addHeader(HttpHeaders.SET_COOKIE, cookie.cleared());
            throw ex;
        }
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.set(rotation.refreshToken()));
        User user = authService.getById(rotation.userId());
        return AuthResponse.of(user, jwtService.issueAccessToken(user));
    }

    /**
     * Sign out: end the session the cookie belongs to and clear it. Always 204, cookie or not.
     * The access token still works until it expires (at most 15 minutes).
     */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@RequestHeader(value = CLIENT_HEADER, required = false) String client,
                       @CookieValue(value = RefreshCookie.NAME, required = false) String token,
                       HttpServletResponse res) {
        requireApp(client);
        if (token != null && !token.isBlank()) {
            refreshTokens.revoke(token);
        }
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.cleared());
    }

    private static void requireApp(String client) {
        if (client == null || client.isBlank()) {
            throw new ForbiddenException("Missing " + CLIENT_HEADER + " header");
        }
    }
}
