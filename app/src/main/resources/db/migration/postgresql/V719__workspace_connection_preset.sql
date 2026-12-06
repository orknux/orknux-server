-- Which plugin's preset of a built-in kind a connection was made from -
-- gmail/gmail_smtp - so the list can say "Gmail (send)" over what is, in every
-- other respect, an ordinary SMTP or IMAP connection. Null for one typed in by
-- hand, which is every connection there already is. Additive: a nullable column
-- an older jar does not know of and leaves alone. SQLite V398 is the same.
ALTER TABLE workspace_connection ADD COLUMN preset VARCHAR(120);
