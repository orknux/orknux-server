-- When a message of a channel or direct chat was last edited, or null if never edited. Issue #126.
ALTER TABLE group_chat_line ADD COLUMN edited_at TIMESTAMPTZ;
