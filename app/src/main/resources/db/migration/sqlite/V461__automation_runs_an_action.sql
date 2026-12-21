-- A project automation rule may run one of the workspace's own actions (alice, #37): which one. Nullable, so an
-- older jar goes on reading and writing the table, and no key, as workflow_id and connection_id have none.
ALTER TABLE issue_automation_action ADD COLUMN action_id INTEGER;
