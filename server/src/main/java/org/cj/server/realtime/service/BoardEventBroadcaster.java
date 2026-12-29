package org.cj.server.realtime.service;

import java.util.UUID;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.broker.AbstractBrokerMessageHandler;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import org.cj.server.auth.security.AuthPrincipal;
import org.cj.server.board.dto.BoardEventType;
import org.cj.server.board.dto.MembershipResponse;
import org.cj.server.board.service.BoardChangedEvent;
import org.cj.server.realtime.BoardTopic;
import org.cj.server.realtime.dto.BoardEvent;

/**
 * The bridge from domain change to live message: listens for {@link BoardChangedEvent} and
 * pushes it onto that board's topic, where every subscribed member is waiting.
 *
 * <p><b>{@code AFTER_COMMIT} is the whole design.</b> The services publish their event inside
 * the write transaction, but this listener deliberately waits for that transaction to commit
 * before broadcasting. Announcing earlier would mean announcing a change that can still be
 * rolled back — subscribers would render a card that never existed, and (worse) a client that
 * reacted by refetching the board could read the pre-change state and "correct" itself back to
 * stale data. The same trick, for the same reason, as {@code PendingInviteResolver}.
 *
 * <p>The consequence of the default {@code fallbackExecution = false} is worth knowing: an
 * event published outside any transaction is silently dropped. That's acceptable because every
 * publisher is a {@code @Transactional} service method, and the alternative — firing for
 * unmanaged callers — would quietly reintroduce the announce-before-commit bug.
 *
 * <p>No transaction of its own, unlike the invite resolver: this listener only reads the event
 * and writes to a socket, so there's no database work needing a fresh transaction.
 */
@Component
public class BoardEventBroadcaster {

    private final SimpMessagingTemplate messaging;
    private final SimpUserRegistry sessions;
    private final SimpleBrokerMessageHandler broker;

    public BoardEventBroadcaster(SimpMessagingTemplate messaging, SimpUserRegistry sessions,
                                 @Qualifier("simpleBrokerMessageHandler") AbstractBrokerMessageHandler broker) {
        this.messaging = messaging;
        this.sessions = sessions;
        this.broker = (SimpleBrokerMessageHandler) broker;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onBoardChanged(BoardChangedEvent event) {
        String topic = BoardTopic.of(event.boardId());
        messaging.convertAndSend(topic, BoardEvent.from(event));
        if (event.type() == BoardEventType.MEMBER_REMOVED
                && event.payload() instanceof MembershipResponse removed && removed.userId() != null) {
            unsubscribe(removed.userId(), topic);
        }
    }

    /**
     * Stop routing this board to a removed member, so a client that ignores MEMBER_REMOVED still
     * gets nothing more. The broker routes on the calling thread, so the removal event itself is
     * already queued for them. Nothing is sent to the client here, on purpose: the broker's own
     * disconnect reply skips the per-session ordering and could overtake the event. The page
     * closes its socket when it shows the removal, and SUBSCRIBE refuses them from now on.
     */
    private void unsubscribe(UUID userId, String topic) {
        sessions.findSubscriptions(s -> topic.equals(s.getDestination())
                        && s.getSession().getUser().getPrincipal() instanceof Authentication auth
                        && auth.getPrincipal() instanceof AuthPrincipal p && p.userId().equals(userId))
                .forEach(s -> {
                    SimpMessageHeaderAccessor headers = SimpMessageHeaderAccessor.create(SimpMessageType.UNSUBSCRIBE);
                    headers.setSessionId(s.getSession().getId());
                    headers.setSubscriptionId(s.getId());
                    broker.getSubscriptionRegistry().unregisterSubscription(
                            MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders()));
                });
    }
}
