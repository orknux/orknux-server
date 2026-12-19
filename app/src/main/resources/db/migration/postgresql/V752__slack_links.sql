-- A person's Slack account, linked to their Orknux one; the one-time codes
-- that link them; and who wrote the message a Slack-started conversation is
-- answering - which together let the browser tools reach the Chrome of the
-- person who wrote to the bot in a Slack direct message.
--
-- slack_link: proven by both halves - the code is made by somebody signed in
-- here and sent from the Slack account, in a direct message to the bot.
-- slack_link_code: a row and not memory, because the socket Slack delivers on
-- may be on another node than the one the code was made on. Only its hash.
-- session_slack_requester: one row per conversation, rewritten by every step a
-- Slack message starts, so each turn is answered for whoever sent it.
--
-- Additive - new tables only - so the rollback floor stays.
CREATE TABLE slack_link (
    id             BIGSERIAL PRIMARY KEY,
    user_id        VARCHAR(255) NOT NULL,
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    slack_user_id  VARCHAR(40)  NOT NULL,
    slack_name     VARCHAR(255),
    connection_id  BIGINT,
    linked_at      TIMESTAMPTZ  NOT NULL
);
CREATE UNIQUE INDEX ux_slack_link_account ON slack_link (slack_team_id, slack_user_id);
CREATE INDEX ix_slack_link_user ON slack_link (user_id);

CREATE TABLE slack_link_code (
    code_hash  VARCHAR(64)  PRIMARY KEY,
    user_id    VARCHAR(255) NOT NULL,
    expires_at TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_slack_link_code_user ON slack_link_code (user_id);

CREATE TABLE session_slack_requester (
    llm_session_id BIGINT       PRIMARY KEY REFERENCES llm_session (id) ON DELETE CASCADE,
    connection_id  BIGINT,
    slack_team_id  VARCHAR(40),
    channel        VARCHAR(40)  NOT NULL,
    channel_type   VARCHAR(20),
    slack_user_id  VARCHAR(40)  NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL
);
