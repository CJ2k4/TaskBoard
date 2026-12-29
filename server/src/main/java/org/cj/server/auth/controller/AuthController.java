package org.cj.server.auth.controller;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import org.cj.server.auth.dto.AuthResponse;
import org.cj.server.auth.dto.GoogleLoginRequest;
import org.cj.server.auth.dto.RefreshRequest;
import org.cj.server.auth.dto.TokenPair;
import org.cj.server.auth.entity.User;
import org.cj.server.auth.service.AuthService;
import org.cj.server.auth.service.JwtService;
import org.cj.server.auth.service.RefreshTokenService;

import jakarta.validation.Valid;

/**
 * Public auth endpoints under {@code /api/auth/**}, which {@code SecurityConfig} leaves open —
 * you can't present a token before you have one. Sign-in is <b>Google-only</b>: password
 * register/login was removed, so the only ways to obtain tokens are exchanging a Google ID token
 * ({@code /google}) or rotating an existing refresh token ({@code /refresh}); {@code /logout}
 * ends a session.
 *
 * <p>Each returns the same {@link AuthResponse} (user + fresh token pair). The controller stays
 * thin: validate input (via {@code @Valid}), delegate to {@link AuthService} / {@link JwtService},
 * shape the response.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final JwtService jwtService;
    private final RefreshTokenService refreshTokens;

    public AuthController(AuthService authService, JwtService jwtService, RefreshTokenService refreshTokens) {
        this.authService = authService;
        this.jwtService = jwtService;
        this.refreshTokens = refreshTokens;
    }

    /**
     * Sign in with Google: verify the ID token, find-or-create the account by verified email,
     * and return a token pair. 200 OK (or 401 on an invalid token). This is the only sign-in
     * path — there is no password login.
     */
    @PostMapping("/google")
    public AuthResponse google(@Valid @RequestBody GoogleLoginRequest req) {
        User user = authService.authenticateWithGoogle(req.idToken());
        return AuthResponse.of(user, new TokenPair(jwtService.issueAccessToken(user), refreshTokens.issue(user.getId())));
    }

    /**
     * Swap a refresh token for a new one plus a fresh access token. 401 for anything that isn't a
     * live refresh token (see {@link RefreshTokenService#rotate}).
     */
    @PostMapping("/refresh")
    public AuthResponse refresh(@Valid @RequestBody RefreshRequest req) {
        RefreshTokenService.Rotation rotation = refreshTokens.rotate(req.refreshToken());
        User user = authService.getById(rotation.userId());
        return AuthResponse.of(user, new TokenPair(jwtService.issueAccessToken(user), rotation.refreshToken()));
    }

    /**
     * Sign out: end the session this refresh token belongs to, so it (and every token it was
     * swapped for) is refused from now on. Always 204, known token or not. The access token
     * still works until it expires (at most 15 minutes).
     */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest req) {
        refreshTokens.revoke(req.refreshToken());
    }
}
