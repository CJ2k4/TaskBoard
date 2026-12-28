-- Each numbered event, kept for a week so a client that missed some can fetch them instead of
-- reloading the board. Written in the same transaction as the change, so a row exists iff the
-- change committed, even if the server dies before broadcasting it.
CREATE TABLE board_event (
    board_id   uuid        NOT NULL REFERENCES board (id) ON DELETE CASCADE,
    seq        bigint      NOT NULL,
    type       varchar(32) NOT NULL,
    actor_id   uuid,
    payload    jsonb       NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (board_id, seq)
);
CREATE INDEX idx_board_event_created_at ON board_event (created_at);
