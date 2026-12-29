package org.cj.server.board.dto;

import java.util.UUID;

/** The 409 for a move from a column the card has left: where it is now, and who moved it there. */
public record MoveConflict(CardResponse card, UUID movedBy) {
}
