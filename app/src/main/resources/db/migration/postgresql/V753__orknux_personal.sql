-- Orknux Personal: what a person's own conversations - their Orknux chats and
-- their Slack direct messages with the bot - have that a workspace's do not.
--
-- session_slack_requester.direct: whether the Slack message a conversation
-- answers was a one-to-one direct message, decided when it is recorded, so the
-- session privacy rule can be one query rather than a channel-name guess.
-- memory_catalog.owner_user_id: a person's own catalog in a workspace, seen by
-- them alone; null is the workspace's, as every catalog was.
-- mcp_server_approved: the MCP servers an administrator approves for people
-- to add with their own credential; personal_mcp_server: what a person added,
-- used in their own conversations in every workspace.
--
-- Additive - a column with a default, a nullable column, new tables - so the
-- rollback floor stays.
ALTER TABLE session_slack_requester ADD COLUMN direct BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE memory_catalog ADD COLUMN owner_user_id VARCHAR(255);
CREATE INDEX ix_memory_catalog_owner ON memory_catalog (workspace_id, owner_user_id);

CREATE TABLE mcp_server_approved (
    id          BIGSERIAL    PRIMARY KEY,
    name        VARCHAR(120) NOT NULL,
    address     VARCHAR(2000) NOT NULL,
    description VARCHAR(1000),
    auth_type   VARCHAR(20)  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    created_by  VARCHAR(255) NOT NULL,
    CONSTRAINT ck_mcp_server_approved_auth CHECK (auth_type IN ('NONE', 'API_KEY', 'BEARER_TOKEN', 'BASIC'))
);
CREATE UNIQUE INDEX ux_mcp_server_approved_name ON mcp_server_approved (lower(name));

CREATE TABLE personal_mcp_server (
    id          BIGSERIAL    PRIMARY KEY,
    user_id     VARCHAR(255) NOT NULL,
    approved_id BIGINT       REFERENCES mcp_server_approved (id) ON DELETE CASCADE,
    name        VARCHAR(120) NOT NULL,
    address     VARCHAR(2000) NOT NULL,
    auth_type   VARCHAR(20)  NOT NULL,
    secret      TEXT,
    enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_personal_mcp_server_auth CHECK (auth_type IN ('NONE', 'API_KEY', 'BEARER_TOKEN', 'BASIC'))
);
CREATE UNIQUE INDEX ux_personal_mcp_server_name ON personal_mcp_server (user_id, lower(name));
