-- The recipe tools, orkbox_recipes and orkbox_recipe, are box tools: Offer or
-- Always while the agent holds a box label, as V580 made the rest. An agent
-- that carries its box tools - orkbox_list marked Always, which V580 did for
-- every agent from before 1.2.0 - carries these too, so its box surface stays
-- whole; one that starts them at Offer, as a new agent does, is left so.
-- Additive.
WITH box_name (ord, name) AS (
  VALUES
    (1, 'orkbox_recipes'),
    (2, 'orkbox_recipe')
),
missing AS (
  SELECT a.id AS agent_id, t.ord, t.name
  FROM agent a
  CROSS JOIN box_name t
  WHERE EXISTS (SELECT 1 FROM agent_required_tool r WHERE r.agent_id = a.id AND r.name = 'orkbox_list')
    AND NOT EXISTS (SELECT 1 FROM agent_required_tool r WHERE r.agent_id = a.id AND r.name = t.name)
)
INSERT INTO agent_required_tool (agent_id, position, name)
SELECT m.agent_id,
       coalesce((SELECT max(r.position) FROM agent_required_tool r WHERE r.agent_id = m.agent_id), -1)
         + row_number() OVER (PARTITION BY m.agent_id ORDER BY m.ord),
       m.name
FROM missing m;
