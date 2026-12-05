-- A connection of type IMAP: a mailbox an agent reads.
--
-- The other half of SMTP. It keeps its host in url, as SMTP does, and its port,
-- user name and security in the smtp_* columns, because those describe a mail
-- server whichever way the mail goes; the password is the secret column, as
-- every credential is. What it adds is the folder it reads, null for INBOX.
--
-- Additive: a wider CHECK and a nullable column, so the rollback floor stays.

ALTER TABLE connection
    DROP CONSTRAINT ck_connection_type;
ALTER TABLE connection
    ADD CONSTRAINT ck_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP'));

ALTER TABLE workspace_connection
    DROP CONSTRAINT ck_workspace_connection_type;
ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP'));

ALTER TABLE workspace_connection
    ADD COLUMN mail_folder VARCHAR(255);
