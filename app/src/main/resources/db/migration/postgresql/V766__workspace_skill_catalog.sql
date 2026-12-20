-- Every workspace starts with a skill catalog of its own, "Workspace skills".
--
-- A skill is written into a catalog and an agent is granted one, so a workspace
-- with none had nowhere for either: its Skills page said "No catalogs yet."
-- until somebody pressed +. The catalog is flagged rather than known by its
-- name, so a rename does not lose it: a skill made with no catalog named goes
-- into it, and a new agent is granted it.
--
-- Additive: a column with a default, and rows only for a workspace that has no
-- skill catalog at all. A workspace that already has catalogs keeps them as
-- they are, and none of them is flagged - the first by name stands in.
ALTER TABLE skill_catalog ADD COLUMN is_default boolean NOT NULL DEFAULT false;

-- Said in the audit first, while the workspaces without one can still be told
-- apart from the ones that have one: made by the system, nobody asked.
INSERT INTO workspace_audit (workspace_id, category, message, date, user_id)
SELECT w.id, 'AGENT', 'Skill catalog Workspace skills added', now(), 'system'
FROM workspace w
WHERE NOT EXISTS (SELECT 1 FROM skill_catalog c WHERE c.workspace_id = w.id);

INSERT INTO skill_catalog (workspace_id, name, created_at, created_by, is_default)
SELECT w.id, 'Workspace skills', now(), 'system', true
FROM workspace w
WHERE NOT EXISTS (SELECT 1 FROM skill_catalog c WHERE c.workspace_id = w.id);
