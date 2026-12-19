-- See V756__agent_plain_model.sql on Postgres.
ALTER TABLE agent ADD COLUMN plain_model BOOLEAN NOT NULL DEFAULT 0;
