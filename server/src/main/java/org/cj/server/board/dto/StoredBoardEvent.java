package org.cj.server.board.dto;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonRawValue;

/**
 * A board event read back from the log for replay. Serializes to the same JSON as the live
 * message on {@code /topic/board/{id}}, so a client handles both the same way. {@code payload}
 * is the JSON exactly as it was stored when the change happened.
 */
public record StoredBoardEvent(
        BoardEventType type,
        UUID boardId,
        long seq,
        UUID actorId,
        String clientId,
        Instant at,
        @JsonRawValue String payload) {
}
