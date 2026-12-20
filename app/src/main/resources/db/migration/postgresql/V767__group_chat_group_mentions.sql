-- @all and @online in a channel: two mentions that name a group of its members.
--
-- group_chat.group_mentions_ask_agents is the channel's setting: whether the
-- agents @all or @online reaches also answer. Off by default - the two are for
-- notifying people, and a message to everybody should not start every agent
-- working.
--
-- group_chat_line says which group mention a message made (ALL or ONLINE, null
-- for one that made none) and who it reached when it was said, as one entry
-- per line - kind, id and name separated by tabs, P for a person and A for an
-- agent. Stored, not worked out again when read: who was online is a fact of
-- the moment the message was sent.
--
-- Additive - a column with a default and two nullable ones - so an older jar
-- still starts on it.
ALTER TABLE group_chat ADD COLUMN group_mentions_ask_agents BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE group_chat_line ADD COLUMN group_mention VARCHAR(8);
ALTER TABLE group_chat_line ADD COLUMN group_reached TEXT;
