-- A client certificate can be read from a workspace variable, like its key, so
-- renewing it is one edit wherever it is used. A copy of its own or a
-- variable, never both. Additive.
ALTER TABLE workspace_connection
    ADD COLUMN client_certificate_variable_id BIGINT;

ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_client_certificate
        CHECK (client_certificate_variable_id IS NULL OR client_certificate IS NULL);
