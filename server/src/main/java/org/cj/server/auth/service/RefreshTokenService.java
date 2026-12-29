package org.cj.server.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.cj.server.auth.repository.RefreshTokenRepository;
import org.cj.server.auth.repository.RefreshTokenRepository.Row;

/**
 * Refresh tokens that can be taken back. Each is 32 random bytes; only its SHA-256 is stored, so
 * a database leak doesn't hand out sessions. A sign-in starts a <b>family</b>; every refresh swaps
 * the token for a new one in that family. Signing out revokes the family.
 *
 * <p>Using a token that was already swapped means two copies exist, so one was probably stolen:
 * the whole family is revoked, which signs out the thief and the real user alike (theft
 * detection). The exception is a reuse within {@link #REUSE_GRACE} of the swap: that is two
 * requests that read the same token at once (several 401s in one tab, or two tabs), and they each
 * get a new token in the family.
 */
@Service
public class RefreshTokenService {

    static final Duration REUSE_GRACE = Duration.ofSeconds(30);

    private static final SecureRandom RANDOM = new SecureRandom();

    /** A successful refresh: whose session it is, and the token that replaces the one sent. */
    public record Rotation(UUID userId, String refreshToken) {}

    private final RefreshTokenRepository tokens;
    private final Duration ttl;

    public RefreshTokenService(RefreshTokenRepository tokens, @Value("${app.jwt.refresh-ttl}") Duration ttl) {
        this.tokens = tokens;
        this.ttl = ttl;
    }

    /** Start a session: the first token of a new family. */
    @Transactional
    public String issue(UUID userId) {
        return insert(userId, UUID.randomUUID(), Instant.now()).raw();
    }

    /**
     * Swap a token for a new one in its family. A 401 (as {@link BadCredentialsException}) for an
     * unknown, expired or revoked token; a reuse after the grace period also revokes the family,
     * which must survive the 401, hence {@code noRollbackFor}.
     */
    @Transactional(noRollbackFor = BadCredentialsException.class)
    public Rotation rotate(String raw) {
        Instant now = Instant.now();
        Row row = tokens.findForUpdate(hash(raw))
                .filter(r -> r.expiresAt().isAfter(now))
                .orElseThrow(RefreshTokenService::refused);
        if (row.revokedAt() == null) {
            Issued next = insert(row.userId(), row.familyId(), now);
            tokens.markReplaced(row.id(), next.id(), now);
            return new Rotation(row.userId(), next.raw());
        }
        boolean race = row.replacedBy() != null
                && row.revokedAt().isAfter(now.minus(REUSE_GRACE))
                && tokens.familyAlive(row.familyId());
        if (race) {
            return new Rotation(row.userId(), insert(row.userId(), row.familyId(), now).raw());
        }
        tokens.revokeFamily(row.familyId(), now);
        throw refused();
    }

    /** Sign out: end the session this token belongs to. Unknown tokens are ignored. */
    @Transactional
    public void revoke(String raw) {
        tokens.revokeFamilyOf(hash(raw), Instant.now());
    }

    /** Expired tokens can't be used or reused, so there's nothing left to keep them for. */
    @Scheduled(fixedDelay = 60 * 60 * 1000)
    @Transactional
    public void purgeExpired() {
        tokens.deleteExpired(Instant.now());
    }

    private record Issued(UUID id, String raw) {}

    private Issued insert(UUID userId, UUID familyId, Instant now) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        UUID id = UUID.randomUUID();
        tokens.insert(id, userId, familyId, hash(raw), now, now.plus(ttl));
        return new Issued(id, raw);
    }

    private static byte[] hash(String raw) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private static BadCredentialsException refused() {
        return new BadCredentialsException("Invalid or expired refresh token");
    }
}
