-- See the Postgres history's V755: the one-time links a Link button carries,
-- and whom one was offered to unasked.
CREATE TABLE slack_link_offer (
    token_hash     VARCHAR(64)  PRIMARY KEY,
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    slack_user_id  VARCHAR(40)  NOT NULL,
    slack_name     VARCHAR(255),
    connection_id  INTEGER,
    workspace_id   INTEGER,
    channel        VARCHAR(40),
    created_at     TIMESTAMP    NOT NULL,
    expires_at     TIMESTAMP    NOT NULL
);
CREATE INDEX ix_slack_link_offer_user ON slack_link_offer (slack_user_id);

CREATE TABLE slack_link_greeting (
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    slack_user_id  VARCHAR(40)  NOT NULL,
    connection_id  INTEGER      NOT NULL,
    greeted_at     TIMESTAMP    NOT NULL,
    PRIMARY KEY (slack_team_id, slack_user_id, connection_id)
);
