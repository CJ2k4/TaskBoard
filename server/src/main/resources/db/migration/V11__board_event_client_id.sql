-- The browser tab that made the change (its X-Client-Id header), so that tab can skip its own
-- echo while the same user's other tabs still apply it. Null for changes made outside a request.
ALTER TABLE board_event ADD COLUMN client_id varchar(64);
