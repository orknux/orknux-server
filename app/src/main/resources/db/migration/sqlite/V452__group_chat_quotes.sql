-- Replying to a message by quoting it; see the Postgres V773.
ALTER TABLE group_chat_line ADD COLUMN quote_index INTEGER;
ALTER TABLE group_chat_line ADD COLUMN quote_user_id VARCHAR(120);
ALTER TABLE group_chat_line ADD COLUMN quote_agent_id INTEGER;
ALTER TABLE group_chat_line ADD COLUMN quote_author VARCHAR(200);
ALTER TABLE group_chat_line ADD COLUMN quote_text TEXT;
ALTER TABLE group_chat_line ADD COLUMN quote_at TIMESTAMP;
ALTER TABLE group_chat_line ADD COLUMN deleted_at TIMESTAMP;
