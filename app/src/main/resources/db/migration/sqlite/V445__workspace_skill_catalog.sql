-- Postgres V766. Every workspace starts with a skill catalog of its own,
-- "Workspace skills", flagged rather than known by its name so a rename does not
-- lose it. Additive: a column with a default, and rows only for a workspace that
-- has no skill catalog at all; one that has catalogs keeps them as they are.
ALTER TABLE skill_catalog ADD COLUMN is_default BOOLEAN NOT NULL DEFAULT FALSE;

-- Said in the audit first, made by the system, for the workspaces about to get one.
INSERT INTO workspace_audit (workspace_id, category, message, date, user_id)
SELECT w.id, 'AGENT', 'Skill catalog Workspace skills added', CURRENT_TIMESTAMP, 'system'
FROM workspace w
WHERE NOT EXISTS (SELECT 1 FROM skill_catalog c WHERE c.workspace_id = w.id);

INSERT INTO skill_catalog (workspace_id, name, created_at, created_by, is_default)
SELECT w.id, 'Workspace skills', CURRENT_TIMESTAMP, 'system', TRUE
FROM workspace w
WHERE NOT EXISTS (SELECT 1 FROM skill_catalog c WHERE c.workspace_id = w.id);
