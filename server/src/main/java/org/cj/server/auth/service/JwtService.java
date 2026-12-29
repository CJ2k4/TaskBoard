package org.cj.server.auth.service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import org.cj.server.auth.entity.User;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Issues and verifies JSON Web Tokens (JWTs). A JWT is a signed, self-describing string:
 * {@code header.payload.signature}. The payload holds claims (who the user is, when the
 * token expires); the signature is an HMAC over header+payload using our secret. Because
 * we can verify that signature, we trust a token without storing any session — that's what
 * makes auth <b>stateless</b>.
 *
 * <p>Only <b>access</b> tokens are JWTs: short-lived (~15 min), sent on every API request. The
 * long-lived refresh token is a random string kept in the database ({@link RefreshTokenService}),
 * because a JWT can't be taken back. Access tokens carry {@code type=access}; anything else
 * signed with this key (refresh JWTs issued before that change) is not an access token.
 *
 * <p>We sign with HMAC-SHA, a symmetric scheme: the same secret signs and verifies. Fine
 * here because only our backend does both. jjwt auto-selects the strongest variant the key
 * length supports (HS256/384/512) — our 54-byte dev secret yields HS384. Anyone holding the
 * secret can forge tokens — hence it comes from config/env, never hard-coded.
 */
@Service
public class JwtService {

    /** Claim name marking a token as "access". */
    static final String CLAIM_TYPE = "type";
    static final String TYPE_ACCESS = "access";

    /** The only profile allowed to sign with {@link #INSECURE_DEFAULT_SECRET}. */
    static final String DEV_PROFILE = "dev";

    /**
     * The throwaway secret from {@code application-dev.properties}. Fine for local dev, but a
     * fatal misconfiguration anywhere else — anyone with the repo could forge tokens with it.
     */
    static final String INSECURE_DEFAULT_SECRET = "dev-only-insecure-secret-change-me-in-prod-0123456789";

    private final SecretKey key;
    private final Duration accessTtl;

    public JwtService(
            @Value("${app.jwt.secret}") String secret,
            @Value("${app.jwt.access-ttl}") Duration accessTtl,
            Environment environment) {
        // Fail closed: both checks run unless something *opts in* to the dev secret, rather than
        // only when something opts in to production. The old guard fired only under a "prod"
        // profile, so a deploy that forgot SPRING_PROFILES_ACTIVE booted on the public secret.
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "app.jwt.secret is not set — set JWT_SECRET to a strong random value (>= 32 bytes, "
                            + "e.g. `openssl rand -base64 48`), or run locally with the \"dev\" profile.");
        }
        // The dev secret is public, so it's refused outside "dev" even when someone copies it
        // into JWT_SECRET by hand.
        if (INSECURE_DEFAULT_SECRET.equals(secret) && !environment.matchesProfiles(DEV_PROFILE)) {
            throw new IllegalStateException(
                    "app.jwt.secret is the public dev secret outside the \"dev\" profile — set "
                            + "JWT_SECRET to a strong random value (>= 32 bytes).");
        }
        // hmacShaKeyFor throws if the secret is shorter than 256 bits (32 bytes) — a
        // built-in guard against a too-weak signing key.
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.accessTtl = accessTtl;
    }

    /** Access token — subject is the user id, plus email/name for convenience. */
    public String issueAccessToken(User user) {
        return baseToken(user, TYPE_ACCESS, accessTtl)
                .claim("email", user.getEmail())
                .claim("name", user.getName())
                .compact();
    }

    /**
     * Verify a token's signature and expiration and return its claims. Throws a
     * {@link io.jsonwebtoken.JwtException} (e.g. {@code ExpiredJwtException},
     * {@code SignatureException}) if the token is invalid, tampered, or expired —
     * callers treat any such failure as "not authenticated".
     */
    public Claims parse(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /** The user id a verified token was issued for. */
    public UUID userId(Claims claims) {
        return UUID.fromString(claims.getSubject());
    }

    /** True if the verified token is an access token, the only kind that authenticates a call. */
    public boolean isAccess(Claims claims) {
        return TYPE_ACCESS.equals(claims.get(CLAIM_TYPE, String.class));
    }

    private io.jsonwebtoken.JwtBuilder baseToken(User user, String type, Duration ttl) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(user.getId().toString())
                .claim(CLAIM_TYPE, type)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(key);
    }
}
