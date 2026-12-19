-- SQLite twin of Postgres V761.
-- Reactions in group chats: an emoji somebody - a person or an agent - put on
-- a message, drawn under it as "👍 2" and read by the channel's agents beside
-- the line, so a message acknowledged with a thumb is known to be.
--
-- A message is addressed as everything about a group chat's thread is: by its
-- place in the thread (message_index), which holds for the life of the group
-- chat because the thread is only ever appended to. Who reacted is a person by
-- username or an agent by id - the shape group_chat_member has - and
-- author_name is the name they had then, as a line keeps its author's.
--
-- One of each emoji per member per message: the two UNIQUE constraints, one per
-- kind of member, since a NULL never collides and so each holds only its own
-- kind. Taking a reaction back deletes its row.
--
-- Additive: a new table; the rollback floor stays.
CREATE TABLE group_chat_reaction (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    group_chat_id INTEGER      NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    message_index INTEGER      NOT NULL,
    user_id       VARCHAR(120),
    agent_id      INTEGER REFERENCES agent (id) ON DELETE CASCADE,
    author_name   VARCHAR(200) NOT NULL,
    emoji         VARCHAR(32)  NOT NULL,
    reacted_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_group_chat_reaction_member CHECK (
        (user_id IS NOT NULL AND agent_id IS NULL)
        OR (user_id IS NULL AND agent_id IS NOT NULL)
    ),
    CONSTRAINT uq_group_chat_reaction_person UNIQUE (group_chat_id, message_index, user_id, emoji),
    CONSTRAINT uq_group_chat_reaction_agent UNIQUE (group_chat_id, message_index, agent_id, emoji)
);
CREATE INDEX group_chat_reaction_group_idx ON group_chat_reaction (group_chat_id, message_index);
