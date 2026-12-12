-- Notifications an agent sends a person, and the devices they reach; see the Postgres V727.
ALTER TABLE issue_news ADD COLUMN link VARCHAR(500);

CREATE TABLE push_subscription (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    user_name    VARCHAR(120)  NOT NULL,
    endpoint     VARCHAR(1000) NOT NULL,
    p256dh       VARCHAR(200)  NOT NULL,
    auth         VARCHAR(100)  NOT NULL,
    label        VARCHAR(200),
    created_at   TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_sent_at TIMESTAMP,
    CONSTRAINT uq_push_subscription_endpoint UNIQUE (endpoint)
);
CREATE INDEX push_subscription_user_idx ON push_subscription (user_name);

CREATE TABLE person_notification (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    workspace_id INTEGER      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    user_name    VARCHAR(120) NOT NULL,
    agent_name   VARCHAR(120) NOT NULL,
    body         TEXT         NOT NULL,
    link         VARCHAR(500),
    session_id   INTEGER,
    due_at       TIMESTAMP    NOT NULL,
    sent_at      TIMESTAMP,
    created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX person_notification_due_idx ON person_notification (sent_at, due_at);
CREATE INDEX person_notification_workspace_idx ON person_notification (workspace_id);
