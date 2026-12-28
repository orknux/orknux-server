-- A project automation rule may run a plugin action directly in "then", optionally overriding the plugin's
-- parameters with references to workspace objects (connections, variables/secrets) rather than raw credentials (#93).
ALTER TABLE issue_automation_action ADD COLUMN plugin_key VARCHAR(120);
ALTER TABLE issue_automation_action ADD COLUMN plugin_action VARCHAR(120);
ALTER TABLE issue_automation_action ADD COLUMN plugin_settings TEXT;
