-- The third mark a skill can have on an agent, beside Offer and Always:
-- Embedded, its whole page written into the system turn under its name. The
-- Postgres history's V758; shaped like agent_required_skill.
CREATE TABLE IF NOT EXISTS agent_embedded_skill
(
    agent_id integer      not null,
    position integer      not null,
    name     varchar(255) not null,
    primary key (agent_id, position),
    constraint agent_embedded_skill_agent_id_fkey FOREIGN KEY (agent_id) REFERENCES agent (id) ON DELETE CASCADE
);
