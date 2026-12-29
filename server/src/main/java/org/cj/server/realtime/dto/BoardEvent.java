package org.cj.server.realtime.dto;

import java.time.Instant;
import java.util.UUID;

import org.cj.server.board.dto.BoardEventType;
import org.cj.server.board.service.BoardChangedEvent;

/**
 * The message clients actually receive on {@code /topic/board/{boardId}} — the public wire
 * format of the real-time layer, serialized to JSON by the broker's Jackson converter.
 *
 * <p>It mirrors {@link BoardChangedEvent} rather than reusing it because the two answer to
 * different masters: the domain event is internal and free to change with the services, while
 * this one is a contract with the browser. The {@code at} stamp is added here, at broadcast
 * time. {@code seq} is the board's event number (see {@code BoardEvents}); null for PRESENCE,
 * which is live state rather than a change, and for BOARD_DELETED. {@code clientId} is the tab that
 * made the change, so that tab can skip its own echo.
 */
public record BoardEvent(
        BoardEventType type,
        UUID boardId,
        Long seq,
        UUID actorId,
        String clientId,
        Instant at,
        Object payload) {

    public static BoardEvent from(BoardChangedEvent event) {
        return new BoardEvent(
                event.type(),
                event.boardId(),
                event.seq(),
                event.actorId(),
                event.clientId(),
                Instant.now(),
                event.payload());
    }
}
