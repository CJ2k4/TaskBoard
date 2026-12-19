package org.cj.server.board.dto;

/**
 * What happened to a board — the discriminator on every real-time message a client receives
 * (M5). Named after the change, not the endpoint, because a client cares that a card moved,
 * not that someone called {@code PATCH /api/cards/{id}/move}.
 *
 * <p>Each constant fixes the shape of the event's payload, and the client switches on it:
 *
 * <ul>
 *   <li>{@code CARD_*} → {@link CardResponse}, except {@code CARD_DELETED} → {@link DeletedRef}.
 *       {@code CARD_DELETED} means "moved to the bin", not "gone for ever" — the card can come
 *       back as {@code CARD_RESTORED}, which carries the whole {@link CardResponse} again so
 *       subscribers can re-insert it without refetching. A retention purge is silent: the card
 *       already left every client's board when it was binned, so there is nothing to announce.</li>
 *   <li>{@code COLUMN_*} → {@link ColumnResponse}, except {@code COLUMN_DELETED} → {@link DeletedRef}</li>
 *   <li>{@code BOARD_UPDATED} → {@link BoardSummary}, {@code BOARD_DELETED} → {@link DeletedRef}</li>
 *   <li>{@code MEMBER_*} → {@link MembershipResponse} (removal included: clients need the
 *       {@code userId} to tell whether the person shown the door was <em>them</em>)</li>
 *   <li>{@code PRESENCE} → {@code List<}{@link org.cj.server.realtime.dto.PresenceViewer}{@code >}
 *       — who is viewing the board right now. Unlike every other constant here it is <em>not</em>
 *       a persisted domain change: it doesn't flow through {@code BoardChangedEvent}, carries a
 *       {@code null actorId} (it must reach everyone, including whoever just joined/left, so no
 *       one skips it as their own echo), and is never written to the activity log.</li>
 *   <li>{@code CARDS_RESPACED}, {@code COLUMNS_RESPACED} → {@link RespacedRanks}: an append or a
 *       move ran out of rank room, so the server rewrote every sibling's rank. Clients must copy
 *       the new ranks, or they would sort later arrivals against stale ones. Like
 *       {@code PRESENCE} they carry a {@code null actorId} (the actor's own screen needs them
 *       too) and are not logged as activity.</li>
 * </ul>
 *
 * <p>It lives in {@code dto} rather than beside the event class in {@code service} so the
 * real-time wire DTO can reference it without a dto→service import.
 */
public enum BoardEventType {
    CARD_CREATED,
    CARD_UPDATED,
    CARD_MOVED,
    CARD_DELETED,
    CARD_RESTORED,

    COLUMN_CREATED,
    COLUMN_UPDATED,
    COLUMN_MOVED,
    COLUMN_DELETED,

    BOARD_UPDATED,
    BOARD_DELETED,

    MEMBER_ADDED,
    MEMBER_UPDATED,
    MEMBER_REMOVED,

    PRESENCE,

    CARDS_RESPACED,
    COLUMNS_RESPACED
}
