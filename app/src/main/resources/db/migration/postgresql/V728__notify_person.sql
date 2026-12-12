-- notify_person: an agent tells the person it works for something, now or later,
-- on their bell, phone and mail. A built-in in BuiltInTools.GRANTED, and a new
-- agent starts with it Always; marked Always on every agent that has not hidden
-- it, in V600's shape so BasicToolsAlwaysTest reads it after V671's code_run.
-- Additive.
WITH basic_name (ord, name) AS (
  VALUES
    (1, 'notify_person')
),
missing AS (
  SELECT a.id AS agent_id, t.ord, t.name
  FROM agent a
  CROSS JOIN basic_name t
  WHERE NOT EXISTS (SELECT 1 FROM agent_hidden_tool h WHERE h.agent_id = a.id AND h.name = t.name)
    AND NOT EXISTS (SELECT 1 FROM agent_required_tool r WHERE r.agent_id = a.id AND r.name = t.name)
)
INSERT INTO agent_required_tool (agent_id, position, name)
SELECT m.agent_id,
       coalesce((SELECT max(r.position) FROM agent_required_tool r WHERE r.agent_id = m.agent_id), -1)
         + row_number() OVER (PARTITION BY m.agent_id ORDER BY m.ord),
       m.name
FROM missing m;
