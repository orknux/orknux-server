-- The third mark a skill can have on an agent, beside Offer and Always:
-- Embedded, its whole page written into the system turn under its name, so
-- the agent follows it without loading it. Shaped like agent_required_skill,
-- and a skill is in at most one of the two - the API keeps them apart.
--
-- A new table, empty for every agent there already is. Additive, so the
-- rollback floor stays.
CREATE TABLE agent_embedded_skill
(
    agent_id bigint       NOT NULL REFERENCES agent (id) ON DELETE CASCADE,
    position integer      NOT NULL,
    name     varchar(255) NOT NULL,
    PRIMARY KEY (agent_id, position)
);
