-- The agents an agent may ask for advice while it works (#87): who, when, whether it is shown the conversation,
-- and whether the agent has to ask before a moment this server sees itself.
-- Additive: a table and a column with a default; the rollback floor stays.
CREATE TABLE agent_advisor (
    agent_id          INTEGER NOT NULL,
    position          INTEGER NOT NULL,
    advisor_id        INTEGER NOT NULL,
    when_to_ask       VARCHAR(1000),
    sees_conversation BOOLEAN NOT NULL DEFAULT TRUE,
    must_ask          VARCHAR(24) NOT NULL DEFAULT 'WHEN_IT_DECIDES',
    PRIMARY KEY (agent_id, position),
    CONSTRAINT fk_agent_advisor_agent FOREIGN KEY (agent_id) REFERENCES agent (id) ON DELETE CASCADE,
    CONSTRAINT ck_agent_advisor_must_ask CHECK (must_ask IN ('WHEN_IT_DECIDES', 'BEFORE_FINISHING', 'BEFORE_PULL_REQUEST'))
);

ALTER TABLE agent ADD COLUMN max_advisor_questions INTEGER NOT NULL DEFAULT 3;
