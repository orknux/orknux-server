-- orknux_create_connection, hidden on every agent there is, as a new agent
-- starts (OrknuxTools.STARTS_HIDDEN): adding a connection stores a credential
-- and opens somewhere this workspace's agents can reach, so its owner turns it
-- on one agent at a time. Additive.
INSERT INTO agent_hidden_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(h.position) FROM agent_hidden_tool h WHERE h.agent_id = a.id), -1) + 1,
       'orknux_create_connection'
FROM agent a
WHERE NOT EXISTS (SELECT 1 FROM agent_hidden_tool h WHERE h.agent_id = a.id AND h.name = 'orknux_create_connection');
