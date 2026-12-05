-- An agent's own mark on a box's recipe, over the box's.
-- The postgres copy, V712, carries the reasoning.

CREATE TABLE agent_recipe_mark
(
    agent_id  integer     not null,
    position  integer     not null,
    box_ref   varchar(40) not null,
    recipe_id integer     not null,
    mark      varchar(10) not null,
    primary key (agent_id, position),
    constraint ck_agent_recipe_mark CHECK (mark IN ('ALWAYS', 'OFFER', 'HIDE')),
    constraint agent_recipe_mark_agent_id_fkey FOREIGN KEY (agent_id) REFERENCES agent(id) ON DELETE CASCADE
);
