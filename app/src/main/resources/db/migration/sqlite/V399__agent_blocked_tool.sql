-- The tools an agent has Blocked; see the Postgres V720.
CREATE TABLE agent_blocked_tool
(
    agent_id integer      not null,
    position integer      not null,
    name     varchar(255) not null,
    primary key (agent_id, position),
    constraint agent_blocked_tool_agent_id_fkey FOREIGN KEY (agent_id) REFERENCES agent(id) ON DELETE CASCADE
);
