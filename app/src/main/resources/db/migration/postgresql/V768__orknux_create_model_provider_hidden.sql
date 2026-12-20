-- orknux_create_model_provider, hidden on every agent there is, as a new agent
-- starts (OrknuxTools.STARTS_HIDDEN): a model provider stores a credential and
-- is somewhere this workspace's agents' conversations are sent, so its owner
-- turns it on one agent at a time, as V731 did for orknux_create_connection.
-- Additive.
INSERT INTO agent_hidden_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(h.position) FROM agent_hidden_tool h WHERE h.agent_id = a.id), -1) + 1,
       'orknux_create_model_provider'
FROM agent a
WHERE NOT EXISTS (SELECT 1 FROM agent_hidden_tool h WHERE h.agent_id = a.id AND h.name = 'orknux_create_model_provider');
