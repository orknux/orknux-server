-- A Link button the bot posts into a Slack direct message: a one-time link
-- made for the Slack user it was posted to, which links that Slack account to
-- whichever Orknux account opens it and confirms - no code to copy.
--
-- slack_link_offer: only its hash is kept; the token travels in the button's
-- address and nowhere else - never in a session, where whoever reads the log
-- could link that Slack user to themselves and read their direct messages.
-- slack_link_greeting: that an unlinked Slack user was offered the button
-- unasked, on their first direct message to one bot, so they are not offered
-- it again on every message.
--
-- Additive - new tables only - so the rollback floor stays.
CREATE TABLE slack_link_offer (
    token_hash     VARCHAR(64)  PRIMARY KEY,
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    slack_user_id  VARCHAR(40)  NOT NULL,
    slack_name     VARCHAR(255),
    connection_id  BIGINT,
    workspace_id   BIGINT,
    channel        VARCHAR(40),
    created_at     TIMESTAMPTZ  NOT NULL,
    expires_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_slack_link_offer_user ON slack_link_offer (slack_user_id);

CREATE TABLE slack_link_greeting (
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    slack_user_id  VARCHAR(40)  NOT NULL,
    connection_id  BIGINT       NOT NULL,
    greeted_at     TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (slack_team_id, slack_user_id, connection_id)
);
