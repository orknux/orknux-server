-- The tools an agent has Blocked: never granted, left out of what
-- tools_ungranted shows it, and refused as not there when it asks for one by
-- name, in a chat or a task. By the name tools_ungranted would give it. A
-- person unblocks one to grant it. Additive, so a patch release may carry it.
CREATE TABLE agent_blocked_tool
(
    agent_id bigint       NOT NULL REFERENCES agent (id) ON DELETE CASCADE,
    position integer      NOT NULL,
    name     varchar(255) NOT NULL,
    PRIMARY KEY (agent_id, position)
);
