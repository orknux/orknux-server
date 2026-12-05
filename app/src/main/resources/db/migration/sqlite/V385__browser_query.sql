-- See the Postgres V706: browser_query granted wherever browser_snapshot is, and Always wherever it is.
INSERT INTO agent_granted_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(g.position) FROM agent_granted_tool g WHERE g.agent_id = a.id), -1) + 1,
       'browser_query'
FROM agent a
WHERE EXISTS (SELECT 1 FROM agent_granted_tool g WHERE g.agent_id = a.id AND g.name = 'browser_snapshot')
  AND NOT EXISTS (SELECT 1 FROM agent_granted_tool g WHERE g.agent_id = a.id AND g.name = 'browser_query');

INSERT INTO agent_required_tool (agent_id, position, name)
SELECT a.id,
       coalesce((SELECT max(r.position) FROM agent_required_tool r WHERE r.agent_id = a.id), -1) + 1,
       'browser_query'
FROM agent a
WHERE EXISTS (SELECT 1 FROM agent_required_tool r WHERE r.agent_id = a.id AND r.name = 'browser_snapshot')
  AND NOT EXISTS (SELECT 1 FROM agent_required_tool r WHERE r.agent_id = a.id AND r.name = 'browser_query');
