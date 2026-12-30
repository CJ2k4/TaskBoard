package org.cj.server.auth.security;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * The refresh token's cookie. httpOnly so page scripts (an injected one included) can't read it,
 * Secure so it never crosses plain HTTP (browsers treat localhost as secure), SameSite=Strict so
 * another site can't make the browser send it, and scoped to {@code /api/auth} so ordinary API
 * calls don't carry it. The frontend and API must be on one site (app.example.com and
 * api.example.com) for the browser to send it at all.
 */
@Component
public class RefreshCookie {

    public static final String NAME = "tb_refresh";
    static final String PATH = "/api/auth";

    private final Duration ttl;

    public RefreshCookie(@Value("${app.jwt.refresh-ttl}") Duration ttl) {
        this.ttl = ttl;
    }

    /** The Set-Cookie value that stores this token. */
    public String set(String token) {
        return build(token, ttl).toString();
    }

    /** The Set-Cookie value that removes the cookie. */
    public String cleared() {
        return build("", Duration.ZERO).toString();
    }

    private static ResponseCookie build(String value, Duration maxAge) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true)
                .secure(true)
                .sameSite("Strict")
                .path(PATH)
                .maxAge(maxAge)
                .build();
    }
}
