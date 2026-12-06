-- Postgres V717: a connection of type REDDIT - a Reddit app, its client id in
-- the new client_id and its secret in the secret column - and the connection a
-- Reddit feed source reads with (feed_source.connection_id). What the
-- workspaces already had is moved by V397.
--
-- SQLite cannot change a CHECK in place, so both tables that name the type are
-- built again with the wider one, by SQLite's procedure for a table other
-- tables point at (https://sqlite.org/lang_altertable.html#otheralter), as V394
-- did: foreign keys off, so dropping the old table cascades nothing; the new
-- one renamed into its place. Off has no effect inside a transaction, which is
-- why this runs outside one (V396__reddit_connection.sql.conf).

PRAGMA foreign_keys = OFF;

-- A savepoint rather than BEGIN, which Flyway's SQLite parser reads as the start of a trigger body.
SAVEPOINT reddit_connection;

CREATE TABLE connection_new
(
    id                           integer not null primary key autoincrement,
    name                         varchar(255) not null,
    type                         varchar(24) not null,
    url                          varchar(1000) not null,
    description                  VARCHAR(500),
    constraint uk_connection_name UNIQUE (name),
    constraint ck_connection_type CHECK (((type) IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT')))
);

INSERT INTO connection_new (id, name, type, url, description)
SELECT id, name, type, url, description FROM connection;

DROP TABLE connection;

ALTER TABLE connection_new RENAME TO connection;

CREATE TABLE workspace_connection_new
(
    id                              integer not null primary key autoincrement,
    workspace_id                    integer not null,
    connection_id                   integer,
    name                            varchar(255) not null,
    type                            varchar(24) not null,
    url                             varchar(1000) not null,
    url_override                    varchar(1000),
    -- V294: which plugin-declared kind of host this is (key/name); HTTP only. Issue #363.
    plugin_type                     varchar(120),
    auth_type                       varchar(16) not null default 'NONE',
    secret                          varchar(4000),
    secret_variable_id              integer,
    last_check_status               varchar(16),
    last_check_message              varchar(500),
    last_checked_at                 timestamp,
    app_token                       varchar(4000),
    app_token_variable_id           integer,
    user_token                      varchar(4000),
    user_token_variable_id          integer,
    smtp_port                       integer,
    smtp_username                   varchar(320),
    smtp_from                       varchar(320),
    smtp_security                   varchar(16) not null default 'STARTTLS',
    description                     VARCHAR(500),
    grant_new_agents                BOOLEAN NOT NULL DEFAULT FALSE,
    client_certificate              TEXT,
    client_key                      TEXT,
    client_key_variable_id          INTEGER,
    client_certificate_variable_id  INTEGER,
    client_key_password             VARCHAR(4000),
    client_key_password_variable_id INTEGER,
    agent_http_paths                BOOLEAN NOT NULL DEFAULT FALSE,
    agent_http_methods              VARCHAR(64) NOT NULL DEFAULT 'GET,HEAD',
    -- The folder an IMAP connection reads; null reads INBOX.
    mail_folder                     VARCHAR(255),
    -- A Reddit connection's app's client id; its secret is the secret column.
    client_id                       VARCHAR(200),
    constraint uk_workspace_connection_name UNIQUE (workspace_id, name),
    constraint ck_workspace_connection_client_key CHECK (client_key_variable_id IS NULL OR client_key IS NULL),
    constraint ck_workspace_connection_client_certificate CHECK (client_certificate_variable_id IS NULL OR client_certificate IS NULL),
    constraint ck_workspace_connection_client_key_password CHECK (client_key_password_variable_id IS NULL OR client_key_password IS NULL),
    constraint ck_workspace_connection_app_token CHECK (app_token_variable_id IS NULL OR app_token IS NULL),
    constraint ck_workspace_connection_user_token CHECK (user_token_variable_id IS NULL OR user_token IS NULL),
    constraint ck_workspace_connection_auth CHECK (((auth_type) IN ('NONE', 'API_KEY', 'BEARER_TOKEN', 'BASIC'))),
    constraint ck_workspace_connection_secret CHECK (secret_variable_id IS NULL OR secret IS NULL),
    constraint ck_workspace_connection_check CHECK (((last_check_status IS NULL) OR ((last_check_status) IN ('CONNECTED', 'FAILED')))),
    constraint ck_workspace_connection_smtp_security CHECK (((smtp_security) IN ('NONE', 'STARTTLS', 'TLS'))),
    constraint ck_workspace_connection_type CHECK (((type) IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT'))),
    constraint team_connection_connection_id_fkey FOREIGN KEY (connection_id) REFERENCES connection(id) ON DELETE SET NULL
);

INSERT INTO workspace_connection_new (id, workspace_id, connection_id, name, type, url, url_override, plugin_type, auth_type, secret, secret_variable_id, last_check_status, last_check_message, last_checked_at, app_token, app_token_variable_id, user_token, user_token_variable_id, smtp_port, smtp_username, smtp_from, smtp_security, description, grant_new_agents, client_certificate, client_key, client_key_variable_id, client_certificate_variable_id, client_key_password, client_key_password_variable_id, agent_http_paths, agent_http_methods, mail_folder)
SELECT id, workspace_id, connection_id, name, type, url, url_override, plugin_type, auth_type, secret, secret_variable_id, last_check_status, last_check_message, last_checked_at, app_token, app_token_variable_id, user_token, user_token_variable_id, smtp_port, smtp_username, smtp_from, smtp_security, description, grant_new_agents, client_certificate, client_key, client_key_variable_id, client_certificate_variable_id, client_key_password, client_key_password_variable_id, agent_http_paths, agent_http_methods, mail_folder FROM workspace_connection;

DROP TABLE workspace_connection;

ALTER TABLE workspace_connection_new RENAME TO workspace_connection;

CREATE INDEX idx_workspace_connection_workspace_id ON workspace_connection (workspace_id);
CREATE INDEX idx_workspace_connection_connection_id ON workspace_connection (connection_id);

-- No foreign key, as on Postgres: workspace_connection is the connection module's.
ALTER TABLE feed_source ADD COLUMN connection_id BIGINT;

RELEASE reddit_connection;

PRAGMA foreign_keys = ON;
