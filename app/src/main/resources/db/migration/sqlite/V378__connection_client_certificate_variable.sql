-- A client certificate read from a workspace variable; see the Postgres migration of the same name. Additive.
ALTER TABLE workspace_connection ADD COLUMN client_certificate_variable_id INTEGER
    CONSTRAINT ck_workspace_connection_client_certificate CHECK (client_certificate_variable_id IS NULL OR client_certificate IS NULL);
