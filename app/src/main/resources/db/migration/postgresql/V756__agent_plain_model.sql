-- That an agent is a model's plain agent: the one a person chats with when
-- they pick a model rather than an agent for a new chat. Made by
-- plainModelAgent the first time, with every built-in switched off and nothing
-- of the workspace's granted, and found again by this mark on every later
-- pick - so the same model always opens on the same agent rather than leaving
-- a new one behind each time.
--
-- False for every agent there already is: none of them was made this way.
-- Additive - a defaulted column - so the rollback floor stays.
ALTER TABLE agent
    ADD COLUMN plain_model BOOLEAN NOT NULL DEFAULT FALSE;
