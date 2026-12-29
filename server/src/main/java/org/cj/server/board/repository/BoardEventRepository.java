package org.cj.server.board.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import org.cj.server.board.dto.BoardEventType;
import org.cj.server.board.dto.StoredBoardEvent;

/**
 * The {@code board_event} log. Plain SQL rather than a JPA entity: rows are written once, read
 * back as a range, and never edited, so an entity would add a composite key class and nothing else.
 */
@Repository
public class BoardEventRepository {

    private final JdbcClient jdbc;

    public BoardEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void append(UUID boardId, long seq, BoardEventType type, UUID actorId, String clientId,
                       String payloadJson, Instant at) {
        jdbc.sql("""
                INSERT INTO board_event (board_id, seq, type, actor_id, client_id, payload, created_at)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)""")
                .params(boardId, seq, type.name(), actorId, clientId, payloadJson, Timestamp.from(at))
                .update();
    }

    /** The board's events numbered above {@code seq}, oldest first, at most {@code limit}. */
    public List<StoredBoardEvent> after(UUID boardId, long seq, int limit) {
        return jdbc.sql("""
                SELECT seq, type, actor_id, client_id, payload::text AS payload, created_at FROM board_event
                WHERE board_id = ? AND seq > ? ORDER BY seq LIMIT ?""")
                .params(boardId, seq, limit)
                .query((rs, i) -> new StoredBoardEvent(
                        BoardEventType.valueOf(rs.getString("type")),
                        boardId,
                        rs.getLong("seq"),
                        rs.getObject("actor_id", UUID.class),
                        rs.getString("client_id"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("payload")))
                .list();
    }

    /** Who caused the board's latest event of {@code type} about {@code cardId}, if it's still kept. */
    public UUID lastActor(UUID boardId, BoardEventType type, UUID cardId) {
        return jdbc.sql("""
                SELECT actor_id FROM board_event
                WHERE board_id = ? AND type = ? AND payload->>'id' = ? ORDER BY seq DESC LIMIT 1""")
                .params(boardId, type.name(), cardId.toString())
                .query(UUID.class)
                .optional()
                .orElse(null);
    }

    public int deleteOlderThan(Instant cutoff) {
        return jdbc.sql("DELETE FROM board_event WHERE created_at < ?")
                .param(Timestamp.from(cutoff))
                .update();
    }
}
