package org.cj.server.board.dto;

/**
 * One field of a card edit: the value the editor started from and the value they want. The
 * server applies it only if the field still holds {@code from} (or already holds {@code to}).
 */
public record FieldChange(String from, String to) {
}
