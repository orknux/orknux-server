-- Which plugin's preset of a built-in kind a connection was made from -
-- gmail/gmail_smtp. The Postgres V719, word for word; see there.
ALTER TABLE workspace_connection ADD COLUMN preset VARCHAR(120);
