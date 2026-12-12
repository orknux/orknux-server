-- Group chats: one conversation held by several people and several agents.
--
-- The messages are Spring AI's, as a chat's are: SPRING_AI_CHAT_MEMORY keyed
-- by group_chat.conversation_id. A person's message is a USER line and an
-- agent's an ASSISTANT line. What that store cannot hold is who said each one,
-- and that is group_chat_line - one row per message, keyed by its place in the
-- thread, the shape chat_message_thinking and chat_answer_take already have.
-- It holds no content, so it is not the messages table the rules forbid.
--
-- group_chat_member is who is in it: a person by username, or an agent with how
-- it replies - MENTIONED, only when @-named, or JUDGES, when it judges a message
-- is for it. `seen` is, for a person, how many messages they have read (the
-- sidebar's count), and for an agent, how many it has already been handed in
-- its own LLM session.
--
-- Additive: three new tables; the rollback floor stays.
CREATE TABLE group_chat (
    id              BIGSERIAL PRIMARY KEY,
    workspace_id    BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    conversation_id VARCHAR(36)  NOT NULL,
    title           VARCHAR(200) NOT NULL,
    created_by      VARCHAR(120) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_message_at TIMESTAMPTZ,
    CONSTRAINT uq_group_chat_conversation UNIQUE (conversation_id)
);
CREATE INDEX group_chat_workspace_idx ON group_chat (workspace_id);

CREATE TABLE group_chat_member (
    id            BIGSERIAL PRIMARY KEY,
    group_chat_id BIGINT       NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    user_id       VARCHAR(120),
    agent_id      BIGINT REFERENCES agent (id) ON DELETE CASCADE,
    replies       VARCHAR(16),
    seen          INTEGER      NOT NULL DEFAULT 0,
    added_by      VARCHAR(120) NOT NULL,
    added_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_group_chat_member_shape CHECK (
        (user_id IS NOT NULL AND agent_id IS NULL AND replies IS NULL)
        OR (user_id IS NULL AND agent_id IS NOT NULL AND replies IN ('MENTIONED', 'JUDGES'))
    ),
    CONSTRAINT uq_group_chat_member_person UNIQUE (group_chat_id, user_id),
    CONSTRAINT uq_group_chat_member_agent UNIQUE (group_chat_id, agent_id)
);
CREATE INDEX group_chat_member_user_idx ON group_chat_member (user_id);

CREATE TABLE group_chat_line (
    id            BIGSERIAL PRIMARY KEY,
    group_chat_id BIGINT       NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    message_index INTEGER      NOT NULL,
    user_id       VARCHAR(120),
    agent_id      BIGINT,
    author_name   VARCHAR(200) NOT NULL,
    said_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_group_chat_line_at UNIQUE (group_chat_id, message_index)
);

-- How many group chats the Chat page's sidebar shows a person before "Show all".
ALTER TABLE app_user ADD COLUMN group_chats_shown INTEGER NOT NULL DEFAULT 5;
