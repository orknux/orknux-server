-- Sprints: a project's issues are listed under one, and an issue in none is in
-- the project's backlog. PLANNED, ACTIVE or CLOSED, with several active at once;
-- the dates are what somebody intends and start or close nothing.
--
-- Additive: an older jar runs on this schema unchanged. Deleting a sprint puts
-- its issues back in the backlog, and a project that sent its new issues there
-- goes back to sending them to the backlog.
CREATE TABLE issue_sprint (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    workspace_id INTEGER      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    project_id   INTEGER      NOT NULL REFERENCES issue_project (id) ON DELETE CASCADE,
    name         VARCHAR(120) NOT NULL,
    goal         TEXT,
    starts_on    DATE,
    ends_on      DATE,
    state        VARCHAR(16)  NOT NULL DEFAULT 'PLANNED',
    created_by   VARCHAR(120) NOT NULL,
    created_at   TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    started_at   TIMESTAMP,
    closed_at    TIMESTAMP,
    CONSTRAINT ck_issue_sprint_state CHECK (state IN ('PLANNED', 'ACTIVE', 'CLOSED'))
);
CREATE INDEX issue_sprint_project_idx ON issue_sprint (project_id);

ALTER TABLE workspace_issue ADD COLUMN sprint_id INTEGER REFERENCES issue_sprint (id) ON DELETE SET NULL;
CREATE INDEX workspace_issue_sprint_idx ON workspace_issue (sprint_id);

-- Where a new issue lands when nobody said: null is the backlog.
ALTER TABLE issue_project ADD COLUMN new_issues_sprint_id INTEGER REFERENCES issue_sprint (id) ON DELETE SET NULL;
