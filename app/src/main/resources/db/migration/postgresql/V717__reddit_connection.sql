-- Reddit is a connection: a workspace's Reddit app - the client id and secret
-- its Reddit feed sources read with - moves from workspace_reddit to a
-- workspace_connection of type REDDIT, set up, tested, shared and copied where
-- every other outside service is, and a Reddit feed source names the
-- connection it reads with.
--
-- The client id is a new column, client_id; the secret is the connection's
-- secret column, as its own encrypted copy or a reference to a workspace
-- variable secret like every credential. The url is Reddit's API, as a Slack
-- connection's is Slack's.
--
-- What the workspaces already had is moved by V718, apart from this so that a
-- test can run the move again on rows of its own.
--
-- Additive: a wider CHECK and two nullable columns. workspace_reddit is kept and
-- no longer read, so an older jar rolled back to still finds its app there; the
-- rollback floor stays.

ALTER TABLE connection
    DROP CONSTRAINT ck_connection_type;
ALTER TABLE connection
    ADD CONSTRAINT ck_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT'));

ALTER TABLE workspace_connection
    DROP CONSTRAINT ck_workspace_connection_type;
ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT'));

ALTER TABLE workspace_connection
    ADD COLUMN client_id VARCHAR(200);

-- No foreign key: workspace_connection is the connection module's, and a
-- module's tables carry none across its boundary. A source whose connection
-- has gone says so when it is read.
ALTER TABLE feed_source
    ADD COLUMN connection_id BIGINT;
