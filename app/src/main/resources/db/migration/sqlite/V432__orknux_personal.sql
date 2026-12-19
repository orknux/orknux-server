-- See the Postgres history's V753: Orknux Personal.
ALTER TABLE session_slack_requester ADD COLUMN direct BOOLEAN NOT NULL DEFAULT 0;

ALTER TABLE memory_catalog ADD COLUMN owner_user_id VARCHAR(255);
CREATE INDEX ix_memory_catalog_owner ON memory_catalog (workspace_id, owner_user_id);

CREATE TABLE mcp_server_approved (
    id          INTEGER      PRIMARY KEY AUTOINCREMENT,
    name        VARCHAR(120) NOT NULL,
    address     VARCHAR(2000) NOT NULL,
    description VARCHAR(1000),
    auth_type   VARCHAR(20)  NOT NULL,
    created_at  TIMESTAMP    NOT NULL,
    created_by  VARCHAR(255) NOT NULL,
    CONSTRAINT ck_mcp_server_approved_auth CHECK (auth_type IN ('NONE', 'API_KEY', 'BEARER_TOKEN', 'BASIC'))
);
CREATE UNIQUE INDEX ux_mcp_server_approved_name ON mcp_server_approved (lower(name));

CREATE TABLE personal_mcp_server (
    id          INTEGER      PRIMARY KEY AUTOINCREMENT,
    user_id     VARCHAR(255) NOT NULL,
    approved_id INTEGER,
    name        VARCHAR(120) NOT NULL,
    address     VARCHAR(2000) NOT NULL,
    auth_type   VARCHAR(20)  NOT NULL,
    secret      TEXT,
    enabled     BOOLEAN      NOT NULL DEFAULT 1,
    created_at  TIMESTAMP    NOT NULL,
    CONSTRAINT ck_personal_mcp_server_auth CHECK (auth_type IN ('NONE', 'API_KEY', 'BEARER_TOKEN', 'BASIC')),
    CONSTRAINT personal_mcp_server_approved_id_fkey FOREIGN KEY (approved_id) REFERENCES mcp_server_approved(id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX ux_personal_mcp_server_name ON personal_mcp_server (user_id, lower(name));
