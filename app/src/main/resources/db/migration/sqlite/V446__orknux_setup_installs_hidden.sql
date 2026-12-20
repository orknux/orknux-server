-- See the Postgres V767: orknux_create_mcp_server, orknux_install_plugin and
-- orknux_install_library hidden on every agent.
INSERT INTO agent_hidden_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(h.position) FROM agent_hidden_tool h WHERE h.agent_id = a.id), -1) + 1,
       'orknux_create_mcp_server'
FROM agent a
WHERE NOT EXISTS (SELECT 1 FROM agent_hidden_tool h WHERE h.agent_id = a.id AND h.name = 'orknux_create_mcp_server');

INSERT INTO agent_hidden_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(h.position) FROM agent_hidden_tool h WHERE h.agent_id = a.id), -1) + 1,
       'orknux_install_plugin'
FROM agent a
WHERE NOT EXISTS (SELECT 1 FROM agent_hidden_tool h WHERE h.agent_id = a.id AND h.name = 'orknux_install_plugin');

INSERT INTO agent_hidden_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(h.position) FROM agent_hidden_tool h WHERE h.agent_id = a.id), -1) + 1,
       'orknux_install_library'
FROM agent a
WHERE NOT EXISTS (SELECT 1 FROM agent_hidden_tool h WHERE h.agent_id = a.id AND h.name = 'orknux_install_library');
