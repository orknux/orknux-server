-- What each {{var:name}} in an agent's boxes' recipes reads for that agent: a
-- workspace variable, by catalog and name, as the agent's catalog grants are
-- held. Additive: an older jar does not know the table.

CREATE TABLE agent_recipe_variable (
    agent_id      BIGINT       NOT NULL REFERENCES agent (id) ON DELETE CASCADE,
    position      INTEGER      NOT NULL,
    parameter     VARCHAR(80)  NOT NULL,
    catalog_name  VARCHAR(120) NOT NULL,
    variable_name VARCHAR(120) NOT NULL,
    PRIMARY KEY (agent_id, position)
);
