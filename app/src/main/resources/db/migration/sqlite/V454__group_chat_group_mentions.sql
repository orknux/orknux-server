-- @all and @online in a channel; see the Postgres V775.
ALTER TABLE group_chat ADD COLUMN group_mentions_ask_agents BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE group_chat_line ADD COLUMN group_mention VARCHAR(8);
ALTER TABLE group_chat_line ADD COLUMN group_reached TEXT;
