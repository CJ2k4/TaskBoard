package org.cj.server.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import org.cj.server.auth.entity.User;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Unit tests for {@link JwtService}. No Spring context — we construct the service directly
 * with a test secret and explicit token lifetimes, which also lets us mint an already-expired
 * token deterministically (negative TTL) instead of sleeping. A {@link MockEnvironment} stands in
 * for the active profiles, so the secret guard can be tested both ways without booting Spring.
 */
class JwtServiceTest {

    // Must be >= 32 bytes for HS256.
    private static final String SECRET = "test-secret-that-is-definitely-long-enough-0123456789";

    private final JwtService jwt = new JwtService(SECRET, Duration.ofMinutes(15), new MockEnvironment());
    private final User user = User.createOAuth("ada@example.com", "Ada", null);

    @Test
    void accessTokenRoundTripsWithClaims() {
        String token = jwt.issueAccessToken(user);

        Claims claims = jwt.parse(token);
        assertThat(jwt.userId(claims)).isEqualTo(user.getId());
        assertThat(claims.get("email", String.class)).isEqualTo("ada@example.com");
        assertThat(claims.get("name", String.class)).isEqualTo("Ada");
        assertThat(jwt.isAccess(claims)).isTrue();
    }

    @Test
    void aRefreshJwtFromBeforeTheSwitchIsNotAnAccessToken() {
        // Refresh tokens used to be JWTs signed with this same key, valid for 7 days.
        String old = Jwts.builder().subject(user.getId().toString()).claim("type", "refresh")
                .expiration(new java.util.Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .compact();

        assertThat(jwt.isAccess(jwt.parse(old))).isFalse();
    }

    @Test
    void tamperedTokenIsRejected() {
        String token = jwt.issueAccessToken(user);
        // Flip the last character of the signature — verification must fail.
        String tampered = token.substring(0, token.length() - 1)
                + (token.endsWith("a") ? "b" : "a");

        assertThatThrownBy(() -> jwt.parse(tampered)).isInstanceOf(JwtException.class);
    }

    @Test
    void tokenSignedWithADifferentSecretIsRejected() {
        JwtService other = new JwtService(
                "a-totally-different-secret-key-value-9876543210abcdef",
                Duration.ofMinutes(15), new MockEnvironment());
        String foreignToken = other.issueAccessToken(user);

        assertThatThrownBy(() -> jwt.parse(foreignToken)).isInstanceOf(JwtException.class);
    }

    @Test
    void expiredTokenIsRejected() {
        // Negative TTL → the token is born already expired.
        JwtService shortLived = new JwtService(SECRET, Duration.ofSeconds(-10), new MockEnvironment());
        String token = shortLived.issueAccessToken(user);

        assertThatThrownBy(() -> jwt.parse(token)).isInstanceOf(ExpiredJwtException.class);
    }

    @Test
    void missingSecretRefusesToBoot() {
        // application.properties leaves app.jwt.secret empty when JWT_SECRET is unset.
        assertThatThrownBy(() -> new JwtService("", Duration.ofMinutes(15), new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");
    }

    @Test
    void devSecretIsRefusedOutsideTheDevProfile() {
        // No profile at all is exactly the forgot-to-configure deploy — it must fail, not pass.
        assertThatThrownBy(() -> new JwtService(JwtService.INSECURE_DEFAULT_SECRET,
                Duration.ofMinutes(15), new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("public dev secret");
    }

    @Test
    void devSecretIsAllowedInTheDevProfile() {
        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles(JwtService.DEV_PROFILE);
        JwtService devJwt = new JwtService(JwtService.INSECURE_DEFAULT_SECRET,
                Duration.ofMinutes(15), dev);

        assertThat(devJwt.userId(devJwt.parse(devJwt.issueAccessToken(user)))).isEqualTo(user.getId());
    }
}
