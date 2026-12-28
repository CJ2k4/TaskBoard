package org.cj.server.board.service;

import java.time.Instant;
import java.util.UUID;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import org.cj.server.board.dto.BoardEventType;
import org.cj.server.board.repository.BoardEventRepository;
import org.cj.server.board.repository.BoardRepository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The one way a service announces a board change: it takes the board's next event number, saves
 * the event to the {@code board_event} log, and publishes a {@link BoardChangedEvent} carrying the
 * number. Must run inside the write's transaction, so the number and the saved row exist only if
 * the change commits. If the server dies before broadcasting, a client that reconnects still
 * fetches the event from the log.
 */
@Component
public class BoardEvents {

    private final BoardRepository boards;
    private final BoardEventRepository log;
    private final ObjectMapper json;
    private final ApplicationEventPublisher publisher;

    public BoardEvents(BoardRepository boards, BoardEventRepository log, ObjectMapper json,
                       ApplicationEventPublisher publisher) {
        this.boards = boards;
        this.log = log;
        this.json = json;
        this.publisher = publisher;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(UUID boardId, UUID actorId, BoardEventType type, Object payload) {
        // Null only for BOARD_DELETED, whose row may already be gone; nobody replays a deleted board.
        Long seq = boards.nextEventSeq(boardId);
        String clientId = clientId();
        if (seq != null) {
            log.append(boardId, seq, type, actorId, clientId, toJson(payload), Instant.now());
        }
        publisher.publishEvent(new BoardChangedEvent(boardId, seq, actorId, clientId, type, payload));
    }

    /**
     * The {@code X-Client-Id} header of the request making this change: a random id per browser
     * tab, echoed back so that tab can skip its own change. Read here, not passed down from every
     * controller, because it only labels the event and never affects what the change does.
     * Null outside a request (a scheduled job) or when the value is too long to be one.
     */
    private static String clientId() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request)) {
            return null;
        }
        String id = request.getRequest().getHeader("X-Client-Id");
        return id != null && id.length() <= 64 ? id : null;
    }

    private String toJson(Object payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Board event payload is not serializable", e);
        }
    }
}
