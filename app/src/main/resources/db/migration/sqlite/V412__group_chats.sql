-- Group chats; see the Postgres V733.
CREATE TABLE group_chat (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    workspace_id    INTEGER      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    conversation_id VARCHAR(36)  NOT NULL,
    title           VARCHAR(200) NOT NULL,
    created_by      VARCHAR(120) NOT NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_message_at TIMESTAMP,
    CONSTRAINT uq_group_chat_conversation UNIQUE (conversation_id)
);
CREATE INDEX group_chat_workspace_idx ON group_chat (workspace_id);

CREATE TABLE group_chat_member (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    group_chat_id INTEGER      NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    user_id       VARCHAR(120),
    agent_id      INTEGER REFERENCES agent (id) ON DELETE CASCADE,
    replies       VARCHAR(16),
    seen          INTEGER      NOT NULL DEFAULT 0,
    added_by      VARCHAR(120) NOT NULL,
    added_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_group_chat_member_shape CHECK (
        (user_id IS NOT NULL AND agent_id IS NULL AND replies IS NULL)
        OR (user_id IS NULL AND agent_id IS NOT NULL AND replies IN ('MENTIONED', 'JUDGES'))
    ),
    CONSTRAINT uq_group_chat_member_person UNIQUE (group_chat_id, user_id),
    CONSTRAINT uq_group_chat_member_agent UNIQUE (group_chat_id, agent_id)
);
CREATE INDEX group_chat_member_user_idx ON group_chat_member (user_id);

CREATE TABLE group_chat_line (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    group_chat_id INTEGER      NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    message_index INTEGER      NOT NULL,
    user_id       VARCHAR(120),
    agent_id      INTEGER,
    author_name   VARCHAR(200) NOT NULL,
    said_at       TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_group_chat_line_at UNIQUE (group_chat_id, message_index)
);

ALTER TABLE app_user ADD COLUMN group_chats_shown INTEGER NOT NULL DEFAULT 5;
