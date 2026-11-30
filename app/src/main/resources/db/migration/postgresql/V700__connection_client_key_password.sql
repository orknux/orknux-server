-- The passphrase a client certificate's private key is protected with, where it
-- is. A credential like the key: encrypted, and a copy of its own or a workspace
-- variable secret, never both. Additive.
ALTER TABLE workspace_connection
    ADD COLUMN client_key_password VARCHAR(4000);

ALTER TABLE workspace_connection
    ADD COLUMN client_key_password_variable_id BIGINT;

ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_client_key_password
        CHECK (client_key_password_variable_id IS NULL OR client_key_password IS NULL);
