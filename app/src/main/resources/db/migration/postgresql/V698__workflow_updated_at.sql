-- When a workflow was last changed: its name, description or status, or its
-- draft graph saved. The Workflows list shows it and can be ordered by it.
-- Additive; a workflow last changed before this is dated by its newest
-- publication where it has one, and left without a date where it has none.
ALTER TABLE workflow ADD COLUMN updated_at TIMESTAMPTZ;

UPDATE workflow w
SET updated_at = (SELECT max(p.published_at) FROM workflow_publication p WHERE p.workflow_id = w.id);
