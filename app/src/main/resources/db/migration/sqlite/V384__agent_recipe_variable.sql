-- What each {{var:name}} in an agent's boxes' recipes reads for that agent.
-- The postgres copy, V705, carries the reasoning.

CREATE TABLE agent_recipe_variable
(
    agent_id      integer      not null,
    position      integer      not null,
    parameter     varchar(80)  not null,
    catalog_name  varchar(120) not null,
    variable_name varchar(120) not null,
    primary key (agent_id, position),
    constraint agent_recipe_variable_agent_id_fkey FOREIGN KEY (agent_id) REFERENCES agent(id) ON DELETE CASCADE
);
