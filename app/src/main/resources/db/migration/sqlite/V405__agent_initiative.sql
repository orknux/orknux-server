-- How far an agent goes on its own before it hands back; see the Postgres V726.
ALTER TABLE agent ADD COLUMN initiative VARCHAR(16) NOT NULL DEFAULT 'DEFAULT'
    CONSTRAINT ck_agent_initiative CHECK (initiative IN ('DEFAULT', 'PASSIVE', 'ACTIVE'));
