-- Project automation; see the Postgres V767.
CREATE TABLE issue_automation (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    workspace_id INTEGER      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    project_id   INTEGER      NOT NULL REFERENCES issue_project (id) ON DELETE CASCADE,
    name         VARCHAR(120) NOT NULL,
    enabled      BOOLEAN      NOT NULL DEFAULT 1,
    trigger_kind VARCHAR(24)  NOT NULL,
    trigger_from VARCHAR(32),
    trigger_to   VARCHAR(32),
    trigger_by   VARCHAR(16)  NOT NULL DEFAULT 'ANY',
    conditions   TEXT         NOT NULL DEFAULT '',
    position     INTEGER      NOT NULL DEFAULT 0,
    created_by   VARCHAR(120) NOT NULL,
    created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_issue_automation_name UNIQUE (project_id, name)
);
CREATE INDEX issue_automation_project_idx ON issue_automation (project_id, trigger_kind);

CREATE TABLE issue_automation_action (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    automation_id INTEGER     NOT NULL REFERENCES issue_automation (id) ON DELETE CASCADE,
    position      INTEGER     NOT NULL DEFAULT 0,
    kind          VARCHAR(16) NOT NULL,
    workflow_id   INTEGER,
    input_mapping TEXT,
    connection_id INTEGER,
    method        VARCHAR(8),
    url           TEXT,
    path          TEXT,
    headers       TEXT,
    body          TEXT
);
CREATE INDEX issue_automation_action_idx ON issue_automation_action (automation_id, position);

CREATE TABLE issue_automation_firing (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    automation_id INTEGER      NOT NULL REFERENCES issue_automation (id) ON DELETE CASCADE,
    workspace_id  INTEGER      NOT NULL,
    issue_id      INTEGER,
    issue_number  INTEGER,
    event_kind    VARCHAR(24)  NOT NULL,
    event_from    VARCHAR(32),
    event_to      VARCHAR(32),
    event_by      VARCHAR(120),
    outcome       VARCHAR(16)  NOT NULL,
    detail        TEXT,
    results       TEXT,
    execution_id  INTEGER,
    http_status   INTEGER,
    at            TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX issue_automation_firing_idx ON issue_automation_firing (automation_id, at);
