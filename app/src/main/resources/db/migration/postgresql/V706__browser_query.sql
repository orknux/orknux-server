-- browser_query, a CSS selector run in the person's Chrome, is a browser tool like
-- browser_snapshot: reaching, so held only where named. An agent that holds
-- browser_snapshot is given it, so a person who ticked the browser tools does
-- not find one missing; and marked Always wherever browser_snapshot is, so an
-- agent carrying its page reading carries both. Additive.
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
