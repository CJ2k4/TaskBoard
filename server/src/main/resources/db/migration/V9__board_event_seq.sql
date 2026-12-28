-- Every board event is numbered, per board, in commit order: a client that sees 7 after 5 knows
-- it missed 6. The counter lives on the board row, so taking the next number also takes the row
-- lock until commit (numbers come out in order), and a rolled-back write gives its number back.
ALTER TABLE board ADD COLUMN event_seq bigint NOT NULL DEFAULT 0;
