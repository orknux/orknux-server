-- When a workflow was last changed; see the Postgres migration of the same name. Additive.
ALTER TABLE workflow ADD COLUMN updated_at TIMESTAMP;

UPDATE workflow
SET updated_at = (SELECT max(p.published_at) FROM workflow_publication p WHERE p.workflow_id = workflow.id);
