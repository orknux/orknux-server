-- orknux_update_box (#135), hidden on every agent there is, as a new agent
-- starts (OrknuxTools.STARTS_HIDDEN): it moves where a box's token is sent,
-- so its owner turns it on one agent at a time, as V767 did for the installs.
-- Additive.
INSERT INTO agent_hidden_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(h.position) FROM agent_hidden_tool h WHERE h.agent_id = a.id), -1) + 1,
       'orknux_update_box'
FROM agent a
WHERE NOT EXISTS (SELECT 1 FROM agent_hidden_tool h WHERE h.agent_id = a.id AND h.name = 'orknux_update_box');
