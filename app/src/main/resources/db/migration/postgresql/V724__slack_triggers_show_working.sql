-- "Show that the bot is working" on for every Slack trigger there already is:
-- it is on by default for a new one, and somebody who wrote in a thread should
-- see the bot heard them whichever release the trigger was made in.
UPDATE workflow_trigger SET show_working = TRUE
WHERE type = 'INCOMING_CONNECTION'
  AND connection_id IN (SELECT id FROM workspace_connection WHERE type = 'SLACK');
