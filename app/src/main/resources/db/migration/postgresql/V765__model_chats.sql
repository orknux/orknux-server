-- A chat on a model is a chat with a model and no agent.
--
-- V756 made "chat with a model" a hidden agent per model - every built-in off,
-- nothing granted, marked plain_model - because chats ran on agents only. That
-- agent showed up on the Agents list as one more row nobody made, and a chat
-- now answers on a model by itself: chat_session.model_id set and agent_id
-- null, run as that same bare agent in memory and never saved. So the chats on
-- a plain agent move to its model, and the plain agents go.
--
-- 1. Which plain agents stay. One somebody wrote a system prompt for is an
--    agent they dressed, and moving its chats to the bare model would drop the
--    prompt without a word; one a workflow, a published graph, another agent's
--    grant, a group chat, a task or a research names would leave that pointing
--    at nothing. Those keep their rows, and their chats, as ordinary agents -
--    the mark is all they lose.
UPDATE agent
SET plain_model = FALSE
WHERE plain_model
  AND (
    COALESCE(TRIM(system_prompt), '') <> ''
    OR EXISTS (SELECT 1 FROM workflow_node n WHERE n.agent_id = agent.id)
    OR EXISTS (SELECT 1 FROM workflow_publication p WHERE p.graph::text ~ ('"agentId": ' || agent.id || '[,}]'))
    OR EXISTS (SELECT 1 FROM agent_agent g WHERE g.granted_id = agent.id)
    OR EXISTS (SELECT 1 FROM group_chat_member m WHERE m.agent_id = agent.id)
    OR EXISTS (SELECT 1 FROM task t WHERE t.agent_id = agent.id)
    OR EXISTS (
      SELECT 1 FROM research r
      WHERE r.planner_agent_id = agent.id OR r.writer_agent_id = agent.id OR r.reviewer_agent_id = agent.id
    )
  );

-- 2. Every chat on a plain agent left is a chat on that agent's model. Where
--    the agent had lost its model the chat keeps the one it last answered on.
UPDATE chat_session
SET model_id = COALESCE((SELECT a.model_id FROM agent a WHERE a.id = chat_session.agent_id), model_id),
    agent_id = NULL
WHERE agent_id IN (SELECT id FROM agent WHERE plain_model);

-- 3. And the plain agents go, with what hangs off them. The foreign keys
--    cascade on both engines; the rows are deleted here by name all the same,
--    so the outcome does not rest on an engine enforcing them during a
--    migration. Its revisions go too - the history of a row nobody can open.
--    Audit entries and session lines name it in text and stay as they are.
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

-- 4. The mark goes with them: nothing saved is a plain agent any more.
--
-- A drop, which is not additive - but the column came in V756 in the same
-- release, so no released jar maps it and none is broken by its going. The
-- rollback floor stays: raising it would refuse a rollback to 1.6.1, which
-- never knew the column and reads a chat with a model and no agent as the
-- bare-model chat it has always answered.
ALTER TABLE agent DROP COLUMN plain_model;
