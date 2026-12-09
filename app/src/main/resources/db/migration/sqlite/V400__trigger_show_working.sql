-- See the Postgres history's V721: a Slack trigger may mark the message it fired on while its runs work.
ALTER TABLE workflow_trigger ADD COLUMN show_working BOOLEAN NOT NULL DEFAULT 0;
