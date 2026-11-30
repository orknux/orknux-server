-- The passphrase of a client certificate's private key; see the Postgres migration of the same name. Additive.
ALTER TABLE workspace_connection ADD COLUMN client_key_password VARCHAR(4000);
ALTER TABLE workspace_connection ADD COLUMN client_key_password_variable_id INTEGER
    CONSTRAINT ck_workspace_connection_client_key_password CHECK (client_key_password_variable_id IS NULL OR client_key_password IS NULL);
