-- Who last edited a card's fields, so a conflicting editor can be told who changed it.
ALTER TABLE card ADD COLUMN edited_by uuid REFERENCES app_user (id) ON DELETE SET NULL;
