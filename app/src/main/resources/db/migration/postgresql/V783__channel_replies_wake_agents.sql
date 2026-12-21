-- Whether a person's reply to an agent's message in a channel asks that agent to
-- answer, as an @mention does. On, which is how every channel has worked so far.
--
-- Additive: one column with a default.
ALTER TABLE group_chat ADD COLUMN replies_wake_agents BOOLEAN NOT NULL DEFAULT TRUE;
