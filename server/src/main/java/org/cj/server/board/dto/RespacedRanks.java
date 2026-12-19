package org.cj.server.board.dto;

import java.util.List;
import java.util.UUID;

import org.cj.server.board.entity.BoardColumn;
import org.cj.server.board.entity.Card;

/**
 * The payload of {@code CARDS_RESPACED} and {@code COLUMNS_RESPACED}: every live item in the
 * re-spaced container, in order, with its new rank. It is sent after the request's own card or
 * column has its final rank, so a client that copies these ranks and re-sorts holds the server's
 * order whichever arrives first, this event or the REST response.
 *
 * @param columnId the column whose cards were re-spaced; {@code null} for a board's columns
 */
public record RespacedRanks(UUID columnId, List<Entry> ranks) {

    public record Entry(UUID id, String rank) {
    }

    public static RespacedRanks ofCards(UUID columnId, List<Card> cards) {
        return new RespacedRanks(columnId, cards.stream().map(c -> new Entry(c.getId(), c.getRank())).toList());
    }

    public static RespacedRanks ofColumns(List<BoardColumn> columns) {
        return new RespacedRanks(null, columns.stream().map(c -> new Entry(c.getId(), c.getRank())).toList());
    }
}
