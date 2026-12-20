-- Pictures and files attached to a channel message; see the Postgres V774.
ALTER TABLE chat_attachment ADD COLUMN group_chat_id INTEGER REFERENCES group_chat (id) ON DELETE CASCADE;
CREATE INDEX idx_chat_attachment_group_chat ON chat_attachment (group_chat_id);
