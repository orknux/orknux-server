-- A connection that signs in as a GitHub App (issue #79): auth_type GITHUB_APP,
-- the App's id in client_id (as a Reddit app's and a Teams bot's are), the
-- App's private key in secret - its own encrypted copy or a workspace variable,
-- like every credential - and which installation of the App it acts as in the
-- new installation_id. The token it sends is minted from those per use and is
-- never stored.
--
-- Additive: a wider CHECK and a nullable column.
ALTER TABLE workspace_connection
    DROP CONSTRAINT ck_workspace_connection_auth;
ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_auth
        CHECK (auth_type IN ('NONE', 'API_KEY', 'BEARER_TOKEN', 'BASIC', 'GITHUB_APP'));

ALTER TABLE workspace_connection ADD COLUMN installation_id VARCHAR(32);
