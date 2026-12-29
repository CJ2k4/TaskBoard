package org.cj.server.board.service;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.cj.server.board.dto.BinnedCardResponse;
import org.cj.server.board.dto.BoardEventType;
import org.cj.server.board.dto.CardResponse;
import org.cj.server.board.dto.DeletedRef;
import org.cj.server.board.dto.FieldChange;
import org.cj.server.board.dto.MoveConflict;
import org.cj.server.board.dto.MoveCardRequest;
import org.cj.server.board.dto.RespacedRanks;
import org.cj.server.board.entity.BoardColumn;
import org.cj.server.board.entity.Card;
import org.cj.server.board.entity.MembershipStatus;
import org.cj.server.board.entity.Role;
import org.cj.server.board.repository.BoardColumnRepository;
import org.cj.server.board.repository.BoardEventRepository;
import org.cj.server.board.repository.BoardMembershipRepository;
import org.cj.server.board.repository.CardRepository;
import org.cj.server.common.exception.ConflictException;
import org.cj.server.common.exception.StaleWriteException;
import org.cj.server.common.exception.NotFoundException;
import org.cj.server.common.ranking.LexoRank;
import org.cj.server.common.ranking.RankExhaustedException;

/**
 * Card business logic. Like columns, every write is authorized and serialized through
 * {@link BoardService#requireBoardWrite} against the card's board, at {@link Role#EDITOR} —
 * cards are board content, so viewers can read them but never change them.
 *
 * <p>Two M2 specifics: new cards are <b>appended</b> within their column via {@link LexoRank},
 * and a card's denormalized {@code boardId} is set from its column at creation — so the
 * board-scoped aggregate read (M2.6) can find every card without joining through columns.
 *
 * <p>Since M5 every mutation also announces itself with a {@link BoardChangedEvent}, which the
 * real-time layer broadcasts to the board's subscribers once the transaction commits.
 */
@Service
public class CardService {

    private final CardRepository cards;
    private final BoardColumnRepository columns;
    private final BoardMembershipRepository memberships;
    private final BoardService boardService;
    private final BoardEvents events;
    private final BoardEventRepository eventLog;

    public CardService(CardRepository cards, BoardColumnRepository columns,
                       BoardMembershipRepository memberships, BoardService boardService,
                       BoardEvents events, BoardEventRepository eventLog) {
        this.cards = cards;
        this.columns = columns;
        this.memberships = memberships;
        this.boardService = boardService;
        this.events = events;
        this.eventLog = eventLog;
    }

    /** Append a card to the end of a column on a board the caller can edit. */
    @Transactional
    public Card create(UUID columnId, UUID userId, String title, String description) {
        UUID boardId = columns.findBoardIdById(columnId)
                .orElseThrow(() -> new NotFoundException("Column not found"));
        boardService.requireBoardWrite(boardId, userId, Role.EDITOR);
        // Re-check under the lock: the column may have been deleted while we waited for it.
        if (!columns.existsById(columnId)) {
            throw new NotFoundException("Column not found");
        }

        Append append = appendRank(columnId);
        // boardId is taken from the column — keeping the denormalized copy correct by construction.
        Card saved = cards.save(Card.create(columnId, boardId, title, description, append.rank()));
        if (append.respaced()) {
            announceRespaced(boardId, columnId);
        }
        announce(saved, userId, BoardEventType.CARD_CREATED);
        return saved;
    }

    /**
     * Edit some of a card's fields. Each change carries the value the editor started from; if
     * any field now holds something else, someone changed it meanwhile, so nothing is applied and
     * the 409 carries the card as it is now. A field already holding the wanted value is not a
     * conflict, so saving the same change twice succeeds.
     */
    @Transactional
    public Card update(UUID cardId, UUID userId, Map<String, FieldChange> changes) {
        if (changes.isEmpty()) {
            throw new IllegalArgumentException("Nothing to change");
        }
        Card card = requireCardOnBoard(cardId, userId, Role.EDITOR);
        Map<String, String> values = new HashMap<>();
        boolean conflict = false;
        for (Map.Entry<String, FieldChange> change : changes.entrySet()) {
            String field = change.getKey();
            String now = card.field(field);
            String to = validValue(card.getBoardId(), field, change.getValue());
            conflict |= !Objects.equals(now, change.getValue().from()) && !Objects.equals(now, to);
            values.put(field, to);
        }
        if (conflict) {
            throw new StaleWriteException("Someone else changed this card", CardResponse.from(card));
        }
        card.edit(values, userId);
        Card saved = cards.save(card);
        announce(saved, userId, BoardEventType.CARD_UPDATED);
        return saved;
    }

    /** The value to store for one field of an edit, or a 400 if it isn't allowed. */
    private String validValue(UUID boardId, String field, FieldChange change) {
        if (change == null) {
            throw new IllegalArgumentException(field + ": expected {from, to}");
        }
        String to = change.to();
        switch (field) {
            case "title" -> {
                if (to == null || to.isBlank() || to.length() > 280) {
                    throw new IllegalArgumentException("Title must be 1 to 280 characters");
                }
            }
            case "description" -> requireMaxLength(field, to, 5000);
            case "label" -> requireMaxLength(field, to, 40);
            case "assigneeId" -> {
                UUID assignee = to == null ? null : UUID.fromString(to);
                requireAssigneeIsMember(boardId, assignee);
                return assignee == null ? null : assignee.toString();
            }
            default -> throw new IllegalArgumentException("Unknown card field: " + field);
        }
        return to;
    }

    private static void requireMaxLength(String field, String value, int max) {
        if (value != null && value.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters");
        }
    }

    /**
     * A card can only be assigned to someone who is an active member of its board. Null means
     * "unassigned" and is always allowed; anyone else is a 400 (a stale roster or bad request).
     */
    private void requireAssigneeIsMember(UUID boardId, UUID assigneeId) {
        if (assigneeId == null) {
            return;
        }
        boolean active = memberships.findByBoardIdAndUserId(boardId, assigneeId)
                .map(m -> m.getStatus() == MembershipStatus.ACTIVE)
                .orElse(false);
        if (!active) {
            throw new IllegalArgumentException("Assignee must be an active member of this board");
        }
    }

    /**
     * Move a card to the board's bin — what "delete a card" has meant since the bin landed. The
     * row survives with {@code deletedAt} set, so it leaves every board read (and every client's
     * board, via {@code CARD_DELETED}) while staying restorable until {@link BinPurgeJob} purges
     * it. Callers see no difference: the endpoint, the status code and the event are unchanged.
     */
    @Transactional
    public void delete(UUID cardId, UUID userId) {
        Card card = requireCardOnBoard(cardId, userId, Role.EDITOR);
        card.moveToBin(userId);
        cards.save(card);
        events.publish(
                card.getBoardId(), userId, BoardEventType.CARD_DELETED, new DeletedRef(card.getId()));
    }

    /**
     * Take a card back out of the bin, appended to the end of the column it came from. Its old
     * rank is not reused — cards created while it was away may have taken that spot — so it is
     * appended like a new card, which is also the least surprising place to find it.
     *
     * <p>The original column is guaranteed to still exist: {@code ColumnService} refuses to
     * delete a column that still holds binned cards, precisely so this never has to guess at a
     * fallback.
     */
    @Transactional
    public Card restore(UUID cardId, UUID userId) {
        lockBoardOf(cardId, userId, Role.EDITOR);
        Card card = cards.findById(cardId)
                .orElseThrow(() -> new NotFoundException("Card not found"));
        if (!card.isBinned()) {
            throw new ConflictException("Card is not in the bin");
        }

        Append append = appendRank(card.getColumnId());
        card.restore(append.rank());
        Card saved = cards.save(card);
        if (append.respaced()) {
            announceRespaced(saved.getBoardId(), saved.getColumnId());
        }
        announce(saved, userId, BoardEventType.CARD_RESTORED);
        return saved;
    }

    /**
     * A board's bin. Readable at {@link Role#VIEWER} — it is board content like any other, and a
     * viewer seeing what was removed is harmless; putting it back is the {@code EDITOR} act.
     */
    @Transactional(readOnly = true)
    public List<BinnedCardResponse> listBin(UUID boardId, UUID userId, Duration retention) {
        boardService.requireBoardAccess(boardId, userId, Role.VIEWER);
        // One lookup of the board's columns, so rendering "was in Backlog" for N cards stays a
        // single query rather than N.
        Map<UUID, String> columnTitles = columns.findByBoardIdOrderByRankAsc(boardId).stream()
                .collect(Collectors.toMap(BoardColumn::getId, BoardColumn::getTitle));
        return cards.findByBoardIdAndDeletedAtIsNotNullOrderByDeletedAtDesc(boardId).stream()
                .map(c -> BinnedCardResponse.from(c, columnTitles.get(c.getColumnId()), retention))
                .toList();
    }

    /**
     * Move a card — the M3 drag-and-drop write. The request names a target column and (at
     * most) a neighbour; the <b>server</b> resolves that intent against its own current order
     * and computes the canonical rank (see {@link MoveCardRequest} for the semantics).
     *
     * <p>If the gap the card must land in has been subdivided to exhaustion,
     * {@link LexoRank#between} throws and we <b>re-balance</b>: every sibling in the target
     * column gets a fresh short key from {@link LexoRank#spread} (order unchanged), then the
     * placement is retried once against the roomy new gaps, and subscribers get the new ranks.
     */
    @Transactional
    public Card move(UUID cardId, UUID userId, MoveCardRequest req) {
        Card card = requireCardOnBoard(cardId, userId, Role.EDITOR);
        if (req.fromColumnId() != null && !req.fromColumnId().equals(card.getColumnId())) {
            UUID movedBy = eventLog.lastActor(card.getBoardId(), BoardEventType.CARD_MOVED, cardId);
            throw new StaleWriteException("Someone else moved this card",
                    new MoveConflict(CardResponse.from(card), movedBy));
        }

        BoardColumn target = columns.findById(req.targetColumnId())
                .orElseThrow(() -> new NotFoundException("Column not found"));
        // Cross-board moves are not a thing: the denormalized card.boardId stays correct
        // precisely because we refuse any target outside the card's own board.
        if (!target.getBoardId().equals(card.getBoardId())) {
            throw new IllegalArgumentException("Target column belongs to a different board");
        }

        // The card's future siblings, in current rank order, minus the card itself (it may
        // already live in the target column when reordering in place).
        List<Card> siblings = cards.findByColumnIdAndDeletedAtIsNullOrderByRankAsc(target.getId()).stream()
                .filter(c -> !c.getId().equals(card.getId()))
                .toList();

        Placement placement = resolvePlacement(siblings, req.afterCardId(), req.beforeCardId());
        String rank;
        boolean respaced = false;
        try {
            rank = LexoRank.between(placement.prev(), placement.next());
        } catch (RankExhaustedException ex) {
            rebalance(siblings);
            respaced = true;
            // Ranks changed under the placement — resolve again, then retry once.
            placement = resolvePlacement(siblings, req.afterCardId(), req.beforeCardId());
            rank = LexoRank.between(placement.prev(), placement.next());
        }

        card.moveTo(target.getId(), rank);
        Card saved = cards.save(card);
        if (respaced) {
            announceRespaced(saved.getBoardId(), target.getId());
        }
        announce(saved, userId, BoardEventType.CARD_MOVED);
        return saved;
    }

    /** Tell the board that a card changed; the real-time layer relays it after commit. */
    private void announce(Card card, UUID actorId, BoardEventType type) {
        events.publish(
                card.getBoardId(), actorId, type, CardResponse.from(card));
    }

    /**
     * Tell the board a column's ranks were re-spaced, listing its live cards as they now stand.
     * Called after the request's own card is saved, so the list already holds its final rank.
     * No actor: the person who triggered it needs the new ranks as much as anyone.
     */
    private void announceRespaced(UUID boardId, UUID columnId) {
        events.publish(boardId, null, BoardEventType.CARDS_RESPACED,
                RespacedRanks.ofCards(columnId, cards.findByColumnIdAndDeletedAtIsNullOrderByRankAsc(columnId)));
    }

    /** Where an append lands, and whether finding room re-spaced the column first. */
    private record Append(String rank, boolean respaced) {}

    /** The rank bounds a move must land between; either side may be null (open end). */
    private record Placement(String prev, String next) {}

    /**
     * Turn "(after X | before X | at the end)" into concrete prev/next rank bounds using the
     * server's sibling order. A neighbour that isn't in the target column (it moved away since the
     * client looked) is skipped: after, then before, then the end.
     */
    private Placement resolvePlacement(List<Card> siblings, UUID afterId, UUID beforeId) {
        int after = indexOf(siblings, afterId);
        if (after != -1) {
            String next = after + 1 < siblings.size() ? siblings.get(after + 1).getRank() : null;
            return new Placement(siblings.get(after).getRank(), next);
        }
        int before = indexOf(siblings, beforeId);
        if (before != -1) {
            String prev = before > 0 ? siblings.get(before - 1).getRank() : null;
            return new Placement(prev, siblings.get(before).getRank());
        }
        // No anchor: append to the end.
        String last = siblings.isEmpty() ? null : siblings.get(siblings.size() - 1).getRank();
        return new Placement(last, null);
    }

    private static int indexOf(List<Card> siblings, UUID id) {
        for (int i = 0; i < siblings.size(); i++) {
            if (siblings.get(i).getId().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    /** A rank after the column's last live card, re-balancing the column if the end is exhausted. */
    private Append appendRank(UUID columnId) {
        String lastRank = cards.findFirstByColumnIdAndDeletedAtIsNullOrderByRankDesc(columnId)
                .map(Card::getRank)
                .orElse(null);
        try {
            return new Append(LexoRank.between(lastRank, null), false);
        } catch (RankExhaustedException ex) {
            List<Card> siblings = cards.findByColumnIdAndDeletedAtIsNullOrderByRankAsc(columnId);
            rebalance(siblings);
            return new Append(LexoRank.between(siblings.get(siblings.size() - 1).getRank(), null), true);
        }
    }

    /** Re-space the whole column: fresh short evenly-spread ranks, same order. */
    private void rebalance(List<Card> siblings) {
        List<String> fresh = LexoRank.spread(siblings.size());
        for (int i = 0; i < siblings.size(); i++) {
            siblings.get(i).rebalanceRank(fresh.get(i));
        }
        cards.saveAll(siblings);
    }

    /**
     * Lock a card's board and assert the caller holds at least {@code required} on it, then load
     * the <b>live</b> card — 404 if the card is gone or the board isn't theirs, 403 if their role
     * is too weak. The card is read only after the lock, so the caller never writes back a copy
     * that a concurrent write has since changed.
     *
     * <p>A binned card is treated as gone: to everything except the bin listing and
     * {@link #restore}, a card in the bin does not exist, so editing or moving one is a 404
     * rather than a silent write to a card nobody can see.
     */
    private Card requireCardOnBoard(UUID cardId, UUID userId, Role required) {
        lockBoardOf(cardId, userId, required);
        return cards.findById(cardId)
                .filter(c -> !c.isBinned())
                .orElseThrow(() -> new NotFoundException("Card not found"));
    }

    private void lockBoardOf(UUID cardId, UUID userId, Role required) {
        UUID boardId = cards.findBoardIdById(cardId)
                .orElseThrow(() -> new NotFoundException("Card not found"));
        boardService.requireBoardWrite(boardId, userId, required);
    }
}
