package org.cj.server.auth.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The {@code refresh_token} table. Plain SQL: the rotation needs a row lock and set-wise updates. */
@Repository
public class RefreshTokenRepository {

    /** One stored token. {@code revokedAt} null means it can still be used. */
    public record Row(UUID id, UUID userId, UUID familyId, Instant expiresAt, Instant revokedAt, UUID replacedBy) {}

    private final JdbcClient jdbc;

    public RefreshTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID userId, UUID familyId, byte[] hash, Instant now, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO refresh_token (id, user_id, family_id, token_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)""")
                .params(id, userId, familyId, hash, Timestamp.from(now), Timestamp.from(expiresAt))
                .update();
    }

    /** The token with this hash, locked until the transaction ends, so two refreshes take turns. */
    public Optional<Row> findForUpdate(byte[] hash) {
        return jdbc.sql("""
                SELECT id, user_id, family_id, expires_at, revoked_at, replaced_by FROM refresh_token
                WHERE token_hash = ? FOR UPDATE""")
                .param(hash)
                .query((rs, i) -> new Row(
                        rs.getObject("id", UUID.class),
                        rs.getObject("user_id", UUID.class),
                        rs.getObject("family_id", UUID.class),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant(),
                        rs.getObject("replaced_by", UUID.class)))
                .optional();
    }

    public void markReplaced(UUID id, UUID replacedBy, Instant now) {
        jdbc.sql("UPDATE refresh_token SET revoked_at = ?, replaced_by = ? WHERE id = ?")
                .params(Timestamp.from(now), replacedBy, id)
                .update();
    }

    /** True while some token of the family can still be used (the session hasn't ended). */
    public boolean familyAlive(UUID familyId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM refresh_token WHERE family_id = ? AND revoked_at IS NULL)")
                .param(familyId)
                .query(Boolean.class)
                .single();
    }

    public void revokeFamily(UUID familyId, Instant now) {
        jdbc.sql("UPDATE refresh_token SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL")
                .params(Timestamp.from(now), familyId)
                .update();
    }

    /** End the session the token with this hash belongs to. Unknown hashes change nothing. */
    public void revokeFamilyOf(byte[] hash, Instant now) {
        jdbc.sql("""
                UPDATE refresh_token SET revoked_at = ?
                WHERE family_id = (SELECT family_id FROM refresh_token WHERE token_hash = ?) AND revoked_at IS NULL""")
                .params(Timestamp.from(now), hash)
                .update();
    }

    public int deleteExpired(Instant now) {
        return jdbc.sql("DELETE FROM refresh_token WHERE expires_at < ?")
                .param(Timestamp.from(now))
                .update();
    }
}
