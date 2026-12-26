-- Whether the threads of a channel show who has seen their replies (#160). Off: who opened a thread stays theirs to know, as it was.
-- read_at is when they read it; null for what was read before this came.
-- An agent's reading is kept apart from its receipt in the channel: named in the channel it reads the channel, not the threads under it.
-- Additive: two columns and a table; the rollback floor stays.
ALTER TABLE group_chat ADD COLUMN thread_receipts BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE group_chat_thread_read ADD COLUMN read_at TIMESTAMP;

CREATE TABLE group_chat_agent_thread_read (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    group_chat_id INTEGER NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    agent_id      INTEGER NOT NULL,
    root_index    INTEGER NOT NULL,
    read_index    INTEGER NOT NULL,
    read_at       TIMESTAMP NOT NULL,
    CONSTRAINT uq_group_chat_agent_thread_read UNIQUE (group_chat_id, agent_id, root_index)
);
