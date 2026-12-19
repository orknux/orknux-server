-- A Slack thread in a direct message with the bot that a person switched to
-- their own Claude Code with `!claude`: what they write there goes to their
-- Claude Code (My Claude Code) instead of to a workflow, and Claude's replies
-- come back into the thread. One row per thread while it is switched; `!claude
-- off` deletes it. Held by the Slack user who switched it and the Orknux
-- account they are linked to, because only that person's messages are sent,
-- and only to that person's Claude Code.
--
-- Additive - a new table only - so the rollback floor stays.
CREATE TABLE slack_claude_thread (
    id             BIGSERIAL    PRIMARY KEY,
    connection_id  BIGINT       NOT NULL,
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    channel        VARCHAR(40)  NOT NULL,
    thread_ts      VARCHAR(40)  NOT NULL,
    slack_user_id  VARCHAR(40)  NOT NULL,
    user_id        VARCHAR(255) NOT NULL,
    since          TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_slack_claude_thread UNIQUE (connection_id, channel, thread_ts)
);
CREATE INDEX ix_slack_claude_thread_user ON slack_claude_thread (user_id);
