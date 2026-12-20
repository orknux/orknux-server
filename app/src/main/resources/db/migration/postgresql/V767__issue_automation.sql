-- Project automation: rules of the form "when this happens to an issue in the
-- project (and it matches), do that". Additive: three new tables and nothing
-- else, so an older jar runs on this schema unchanged.
CREATE TABLE issue_automation (
    id           BIGSERIAL PRIMARY KEY,
    workspace_id BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    project_id   BIGINT       NOT NULL REFERENCES issue_project (id) ON DELETE CASCADE,
    name         VARCHAR(120) NOT NULL,
    enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    -- ISSUE_CREATED, STATUS_CHANGED or COMMENT_ADDED; the registry is the application's.
    trigger_kind VARCHAR(24)  NOT NULL,
    -- STATUS_CHANGED: the status keys it moved from and to; null is any.
    trigger_from VARCHAR(32),
    trigger_to   VARCHAR(32),
    -- COMMENT_ADDED: ANY, PERSON or AGENT.
    trigger_by   VARCHAR(16)  NOT NULL DEFAULT 'ANY',
    -- The conditions as a query in the board's language; empty is always.
    conditions   TEXT         NOT NULL DEFAULT '',
    position     INTEGER      NOT NULL DEFAULT 0,
    created_by   VARCHAR(120) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_issue_automation_name UNIQUE (project_id, name)
);
CREATE INDEX issue_automation_project_idx ON issue_automation (project_id, trigger_kind);

-- What a rule does, in order. No key to a workflow or a connection: those belong to
-- other modules, and a rule whose workflow has gone says so when it fires.
CREATE TABLE issue_automation_action (
    id            BIGSERIAL PRIMARY KEY,
    automation_id BIGINT      NOT NULL REFERENCES issue_automation (id) ON DELETE CASCADE,
    position      INTEGER     NOT NULL DEFAULT 0,
    kind          VARCHAR(16) NOT NULL,
    workflow_id   BIGINT,
    input_mapping TEXT,
    connection_id BIGINT,
    method        VARCHAR(8),
    url           TEXT,
    path          TEXT,
    headers       TEXT,
    body          TEXT
);
CREATE INDEX issue_automation_action_idx ON issue_automation_action (automation_id, position);

-- Each firing: which rule, which issue, what happened to it, and what came of it.
-- The issue is a number and an id with no key, so the history outlives the issue.
CREATE TABLE issue_automation_firing (
    id            BIGSERIAL PRIMARY KEY,
    automation_id BIGINT       NOT NULL REFERENCES issue_automation (id) ON DELETE CASCADE,
    workspace_id  BIGINT       NOT NULL,
    issue_id      BIGINT,
    issue_number  INTEGER,
    event_kind    VARCHAR(24)  NOT NULL,
    event_from    VARCHAR(32),
    event_to      VARCHAR(32),
    event_by      VARCHAR(120),
    outcome       VARCHAR(16)  NOT NULL,
    detail        TEXT,
    -- One JSON line per action: what it did, the run it started or the HTTP status it got.
    results       TEXT,
    execution_id  BIGINT,
    http_status   INTEGER,
    at            TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX issue_automation_firing_idx ON issue_automation_firing (automation_id, at);
