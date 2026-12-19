-- A connection of type TEAMS: a Microsoft Teams bot - an Azure Bot, or a
-- custom engine agent built on one - that Teams delivers messages to and that
-- answers back. Its app id is client_id, as a Reddit app's is; its client secret
-- the secret column, its own encrypted copy or a workspace variable like every
-- credential; and the directory it belongs to the new tenant_id, since a bot is
-- single-tenant now and its tokens come from its own tenant. The url is the Bot
-- Framework's, fixed as Slack's is Slack's.
--
-- V160 took an older TEAMS type away, when it meant an incoming webhook; this
-- is a different thing under the same name, and no row of the old one is left.
--
-- Additive: a wider CHECK and a nullable column.
ALTER TABLE connection
    DROP CONSTRAINT ck_connection_type;
ALTER TABLE connection
    ADD CONSTRAINT ck_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT', 'SMPP', 'TEAMS'));

ALTER TABLE workspace_connection
    DROP CONSTRAINT ck_workspace_connection_type;
ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT', 'SMPP', 'TEAMS'));

ALTER TABLE workspace_connection ADD COLUMN tenant_id VARCHAR(64);
