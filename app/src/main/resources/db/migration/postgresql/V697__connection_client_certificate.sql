-- A client certificate for a connection whose far end asks the client to prove
-- who it is in the TLS handshake - a Kafka cluster with mutual TLS. The
-- certificate is public and kept as typed; its private key is a credential,
-- encrypted like every other and, like every other, either a copy of its own or
-- a workspace variable secret, never both. TEXT rather than VARCHAR(4000): a
-- 4096-bit key in its encrypted envelope is longer than that. Additive.
ALTER TABLE workspace_connection
    ADD COLUMN client_certificate TEXT;

ALTER TABLE workspace_connection
    ADD COLUMN client_key TEXT;

ALTER TABLE workspace_connection
    ADD COLUMN client_key_variable_id BIGINT;

ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_client_key
        CHECK (client_key_variable_id IS NULL OR client_key IS NULL);
