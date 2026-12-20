-- Projects: what a workspace's issues and boards belong to, as a Jira project
-- wraps a set of issues. Issue numbers stay per workspace ("#28"); the project's
-- key is shown beside the number ("ORK #28") and is not part of it, so moving an
-- issue to another project keeps its number.
--
-- Additive: both new columns are nullable, so an older jar runs on this schema
-- unchanged. The application never leaves an issue or a board without a project
-- (it files into the workspace's default one), but the column does not say so,
-- because ON DELETE SET NULL is what lets a workspace be deleted in any order.
CREATE TABLE issue_project (
    id           BIGSERIAL PRIMARY KEY,
    workspace_id BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    -- Capital letters only, 2 to 10, unique in the workspace.
    key          VARCHAR(10)  NOT NULL,
    name         VARCHAR(120) NOT NULL,
    description  TEXT,
    color        VARCHAR(32),
    icon         VARCHAR(40),
    -- Archived: kept, listed apart, and no longer offered to file new issues in.
    archived     BOOLEAN      NOT NULL DEFAULT FALSE,
    created_by   VARCHAR(120) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_issue_project_key UNIQUE (workspace_id, key)
);

-- Every workspace gets a project named after it, with a key derived from its
-- name: its first three letters, capitalised ("Orknux" is ORK), or WS where the
-- name has fewer than two.
INSERT INTO issue_project (workspace_id, key, name, created_by)
SELECT w.id,
       CASE WHEN length(w.letters) >= 2 THEN upper(substring(w.letters FROM 1 FOR 3)) ELSE 'WS' END,
       CASE WHEN btrim(w.name) = '' THEN 'Workspace' ELSE substring(w.name FROM 1 FOR 120) END,
       'system'
FROM (SELECT id, name, regexp_replace(name, '[^A-Za-z]', '', 'g') AS letters FROM workspace) w;

ALTER TABLE workspace_issue ADD COLUMN project_id BIGINT REFERENCES issue_project (id) ON DELETE SET NULL;
ALTER TABLE issue_board ADD COLUMN project_id BIGINT REFERENCES issue_project (id) ON DELETE SET NULL;

-- Every existing issue and board lands in its workspace's one project.
UPDATE workspace_issue
SET project_id = (SELECT p.id FROM issue_project p WHERE p.workspace_id = workspace_issue.workspace_id);
UPDATE issue_board
SET project_id = (SELECT p.id FROM issue_project p WHERE p.workspace_id = issue_board.workspace_id);

CREATE INDEX workspace_issue_project_idx ON workspace_issue (workspace_id, project_id);
CREATE INDEX issue_board_project_idx ON issue_board (project_id);
