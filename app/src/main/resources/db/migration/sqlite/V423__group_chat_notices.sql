-- SQLite twin of Postgres V744.
-- What happened in a channel, said in the conversation: somebody added,
-- removed or leaving, the channel started or renamed, an agent told to reply
-- differently. One row per notice, drawn between the messages and read by the
-- channel's agents as part of what was said.
--
-- Kept beside the thread rather than in it. The messages are Spring AI's
-- (SPRING_AI_CHAT_MEMORY), and a notice put there would be a line an agent is
-- handed as somebody's words, a line the unread count counts, and a line the
-- wake logic reads as the last thing said. message_index is where it falls:
-- the thread's length when it happened, so it is drawn before the message of
-- that index and after everything said before it.
--
-- people and agents are the names the notice is about, as they were called
-- then, one per line; detail is the new title, or the new reply setting.
--
-- Channels already there are given the line they would have been started with.
--
-- Additive: a new table; the rollback floor stays.
CREATE TABLE group_chat_notice (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    group_chat_id INTEGER      NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    message_index INTEGER      NOT NULL,
    kind          VARCHAR(16)  NOT NULL,
    actor_id      VARCHAR(120) NOT NULL,
    actor_name    VARCHAR(200) NOT NULL,
    people        TEXT,
    agents        TEXT,
    detail        VARCHAR(200),
    said_at       TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_group_chat_notice_kind CHECK (kind IN ('STARTED', 'ADDED', 'REMOVED', 'LEFT', 'RENAMED', 'REPLIES'))
);
CREATE INDEX group_chat_notice_group_idx ON group_chat_notice (group_chat_id, message_index);

INSERT INTO group_chat_notice (group_chat_id, message_index, kind, actor_id, actor_name, said_at)
SELECT g.id, 0, 'STARTED', g.created_by, COALESCE(NULLIF(u.display_name, ''), g.created_by), g.created_at
FROM group_chat g
LEFT JOIN app_user u ON u.username = g.created_by
WHERE g.direct_pair IS NULL;
