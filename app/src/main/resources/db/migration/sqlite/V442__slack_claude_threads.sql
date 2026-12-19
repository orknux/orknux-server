-- See the Postgres history's V763: a Slack direct-message thread switched to
-- its person's own Claude Code with `!claude`.
CREATE TABLE slack_claude_thread (
    id             INTEGER      PRIMARY KEY AUTOINCREMENT,
    connection_id  INTEGER      NOT NULL,
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    channel        VARCHAR(40)  NOT NULL,
    thread_ts      VARCHAR(40)  NOT NULL,
    slack_user_id  VARCHAR(40)  NOT NULL,
    user_id        VARCHAR(255) NOT NULL,
    since          TIMESTAMP    NOT NULL,
    CONSTRAINT uq_slack_claude_thread UNIQUE (connection_id, channel, thread_ts)
);
CREATE INDEX ix_slack_claude_thread_user ON slack_claude_thread (user_id);
