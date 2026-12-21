-- Threads in channels; see the Postgres V776.
ALTER TABLE group_chat_line ADD COLUMN parent_index INTEGER;
CREATE INDEX group_chat_line_parent_idx ON group_chat_line (group_chat_id, parent_index);
