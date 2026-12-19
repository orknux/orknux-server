-- See the Postgres history's V752: linked Slack accounts, their one-time codes,
-- and who wrote the message a Slack-started conversation answers.
CREATE TABLE slack_link (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id        VARCHAR(255) NOT NULL,
    slack_team_id  VARCHAR(40)  NOT NULL DEFAULT '',
    slack_user_id  VARCHAR(40)  NOT NULL,
    slack_name     VARCHAR(255),
    connection_id  INTEGER,
    linked_at      TIMESTAMP    NOT NULL
);
CREATE UNIQUE INDEX ux_slack_link_account ON slack_link (slack_team_id, slack_user_id);
CREATE INDEX ix_slack_link_user ON slack_link (user_id);

CREATE TABLE slack_link_code (
    code_hash  VARCHAR(64)  PRIMARY KEY,
    user_id    VARCHAR(255) NOT NULL,
    expires_at TIMESTAMP    NOT NULL
);
CREATE INDEX ix_slack_link_code_user ON slack_link_code (user_id);

CREATE TABLE session_slack_requester (
    llm_session_id INTEGER      PRIMARY KEY,
    connection_id  INTEGER,
    slack_team_id  VARCHAR(40),
    channel        VARCHAR(40)  NOT NULL,
    channel_type   VARCHAR(20),
    slack_user_id  VARCHAR(40)  NOT NULL,
    updated_at     TIMESTAMP    NOT NULL,
    CONSTRAINT session_slack_requester_llm_session_id_fkey FOREIGN KEY (llm_session_id) REFERENCES llm_session(id) ON DELETE CASCADE
);
