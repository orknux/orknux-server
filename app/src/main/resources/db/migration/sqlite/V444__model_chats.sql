-- See V765__model_chats.sql on Postgres: chats on a model's plain agent become
-- chats on the model, and the plain agents go - but for one with a system
-- prompt or something naming it, which stays an ordinary agent.
UPDATE agent
SET plain_model = 0
WHERE plain_model
  AND (
    COALESCE(TRIM(system_prompt), '') <> ''
    OR EXISTS (SELECT 1 FROM workflow_node n WHERE n.agent_id = agent.id)
    OR EXISTS (
      SELECT 1 FROM workflow_publication p
      WHERE p.graph LIKE '%"agentId":' || agent.id || ',%' OR p.graph LIKE '%"agentId":' || agent.id || '}%'
         OR p.graph LIKE '%"agentId": ' || agent.id || ',%' OR p.graph LIKE '%"agentId": ' || agent.id || '}%'
    )
    OR EXISTS (SELECT 1 FROM agent_agent g WHERE g.granted_id = agent.id)
    OR EXISTS (SELECT 1 FROM group_chat_member m WHERE m.agent_id = agent.id)
    OR EXISTS (SELECT 1 FROM task t WHERE t.agent_id = agent.id)
    OR EXISTS (
      SELECT 1 FROM research r
      WHERE r.planner_agent_id = agent.id OR r.writer_agent_id = agent.id OR r.reviewer_agent_id = agent.id
    )
  );

UPDATE chat_session
SET model_id = COALESCE((SELECT a.model_id FROM agent a WHERE a.id = chat_session.agent_id), model_id),
    agent_id = NULL
WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);

DELETE FROM agent_mcp_server WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_memory_catalog WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_skill_catalog WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_secret_catalog WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_variable_catalog WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_recipe_variable WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_recipe_mark WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_hidden_skill WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_required_skill WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_embedded_skill WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_granted_tool WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_required_tool WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_hidden_tool WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_delegated_tool WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_blocked_tool WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_creatable_model WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_connection WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent_agent WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM component_revision WHERE kind = 'AGENT' AND component_id IN (SELECT id FROM agent WHERE plain_model);
DELETE FROM agent WHERE plain_model;

-- Nothing indexes or constrains the column, so SQLite drops it in place.
ALTER TABLE agent DROP COLUMN plain_model;
