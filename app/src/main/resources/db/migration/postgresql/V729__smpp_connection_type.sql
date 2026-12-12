-- A connection of type SMPP: an SMS gateway or a carrier's SMSC, spoken to over
-- SMPP, so an agent can send a text message. Its host is url, its port and its
-- system id the smtp_port and smtp_username columns - they describe a server
-- whichever protocol it speaks, as IMAP's do - its password the secret, and the
-- sender a phone shows (a number or a short name) smtp_from.
--
-- Additive: a wider CHECK and nothing else.
ALTER TABLE connection
    DROP CONSTRAINT ck_connection_type;
ALTER TABLE connection
    ADD CONSTRAINT ck_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT', 'SMPP'));

ALTER TABLE workspace_connection
    DROP CONSTRAINT ck_workspace_connection_type;
ALTER TABLE workspace_connection
    ADD CONSTRAINT ck_workspace_connection_type
        CHECK (type IN ('SLACK', 'SMTP', 'HTTP', 'IMAP', 'REDDIT', 'SMPP'));
