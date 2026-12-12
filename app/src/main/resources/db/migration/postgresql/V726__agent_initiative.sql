-- How far an agent goes on its own before it hands back to the person.
--
-- DEFAULT says nothing to the model, so every existing agent behaves exactly as
-- it did. PASSIVE keeps to what was asked; ACTIVE does the next step itself and
-- keeps trying until the goal is reached, asking only before what is risky. A
-- workflow node may override it with its own `initiative` parameter.
ALTER TABLE agent ADD COLUMN initiative VARCHAR(16) NOT NULL DEFAULT 'DEFAULT'
    CONSTRAINT ck_agent_initiative CHECK (initiative IN ('DEFAULT', 'PASSIVE', 'ACTIVE'));
