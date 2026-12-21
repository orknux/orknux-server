-- Whether a reply to an agent's message wakes it; see the Postgres V783.
ALTER TABLE group_chat ADD COLUMN replies_wake_agents BOOLEAN NOT NULL DEFAULT TRUE;
