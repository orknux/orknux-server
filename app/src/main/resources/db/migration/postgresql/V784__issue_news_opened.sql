-- One notification opened on its own, beside the mark that says how far its reader
-- has read altogether. Additive: a column with a default.
ALTER TABLE issue_news ADD COLUMN opened BOOLEAN NOT NULL DEFAULT FALSE;
