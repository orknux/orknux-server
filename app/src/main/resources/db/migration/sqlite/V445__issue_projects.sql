-- Projects over a workspace's issues and boards; see the Postgres V766.
CREATE TABLE issue_project (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    workspace_id INTEGER      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    key          VARCHAR(10)  NOT NULL,
    name         VARCHAR(120) NOT NULL,
    description  TEXT,
    color        VARCHAR(32),
    icon         VARCHAR(40),
    archived     BOOLEAN      NOT NULL DEFAULT 0,
    created_by   VARCHAR(120) NOT NULL,
    created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_issue_project_key UNIQUE (workspace_id, key)
);

-- Every workspace gets a project named after it, keyed by the first three
-- letters of its name, capitalised, or WS where it has fewer than two. SQLite
-- has no regexp_replace, so the letters are collected a character at a time.
WITH RECURSIVE letters (workspace_id, pos, acc) AS (
    SELECT id, 1, '' FROM workspace
    UNION ALL
    SELECT l.workspace_id,
           l.pos + 1,
           l.acc || CASE WHEN substr(upper(w.name), l.pos, 1) BETWEEN 'A' AND 'Z' THEN substr(upper(w.name), l.pos, 1) ELSE '' END
    FROM letters l
    JOIN workspace w ON w.id = l.workspace_id
    WHERE l.pos <= length(w.name)
)
INSERT INTO issue_project (workspace_id, key, name, created_by)
SELECT w.id,
       CASE WHEN length(l.acc) >= 2 THEN substr(l.acc, 1, 3) ELSE 'WS' END,
       CASE WHEN trim(w.name) = '' THEN 'Workspace' ELSE substr(w.name, 1, 120) END,
       'system'
FROM workspace w
JOIN letters l ON l.workspace_id = w.id AND l.pos = length(w.name) + 1;

ALTER TABLE workspace_issue ADD COLUMN project_id INTEGER REFERENCES issue_project (id) ON DELETE SET NULL;
ALTER TABLE issue_board ADD COLUMN project_id INTEGER REFERENCES issue_project (id) ON DELETE SET NULL;

UPDATE workspace_issue
SET project_id = (SELECT p.id FROM issue_project p WHERE p.workspace_id = workspace_issue.workspace_id);
UPDATE issue_board
SET project_id = (SELECT p.id FROM issue_project p WHERE p.workspace_id = issue_board.workspace_id);

CREATE INDEX workspace_issue_project_idx ON workspace_issue (workspace_id, project_id);
CREATE INDEX issue_board_project_idx ON issue_board (project_id);
