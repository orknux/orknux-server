-- A client certificate and its private key, for mutual TLS; see the Postgres
-- migration of the same name. SQLite adds a CHECK only with its column. Additive.
ALTER TABLE workspace_connection ADD COLUMN client_certificate TEXT;
ALTER TABLE workspace_connection ADD COLUMN client_key TEXT;
ALTER TABLE workspace_connection ADD COLUMN client_key_variable_id INTEGER
    CONSTRAINT ck_workspace_connection_client_key CHECK (client_key_variable_id IS NULL OR client_key IS NULL);
