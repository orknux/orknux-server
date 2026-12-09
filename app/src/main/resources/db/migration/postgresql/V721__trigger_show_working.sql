-- A Slack trigger may mark the message it fired on while its runs work:
-- "is typing..." under it, or an hourglass on it. Off for every trigger there is.
ALTER TABLE workflow_trigger ADD COLUMN show_working BOOLEAN NOT NULL DEFAULT FALSE;
