package org.cj.server.board.dto;

import java.util.UUID;

import jakarta.validation.constraints.NotNull;

/**
 * Body of {@code PATCH /api/cards/{id}/move} — a move expressed as <b>intent</b>, never a
 * rank. The card goes into {@code targetColumnId} (which may be its current column):
 *
 * <ul>
 *   <li>{@code afterCardId} set → immediately after that card;</li>
 *   <li>else {@code beforeCardId} set → immediately before that card;</li>
 *   <li>neither → appended to the end of the column.</li>
 * </ul>
 *
 * If both are sent, {@code afterCardId} wins. Neighbours are resolved against the
 * <em>server's</em> current order, so a slightly stale client still lands a valid,
 * near-intended placement — the server is the ordering authority, and the response carries
 * the canonical {@code rank} to reconcile to. A named neighbour that is no longer in the target
 * column is skipped: after, then before, then the end.
 *
 * <p>{@code fromColumnId} is the column the card was dragged from. If the card has since left it,
 * someone else moved it first, and the move is refused with a 409 ({@link MoveConflict}). Omitted,
 * nothing is checked.
 */
public record MoveCardRequest(
        @NotNull UUID targetColumnId,
        UUID beforeCardId,
        UUID afterCardId,
        UUID fromColumnId) {
}
