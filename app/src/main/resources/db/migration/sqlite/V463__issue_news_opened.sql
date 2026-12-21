-- One notification opened on its own; see the Postgres V784.
ALTER TABLE issue_news ADD COLUMN opened BOOLEAN NOT NULL DEFAULT FALSE;
