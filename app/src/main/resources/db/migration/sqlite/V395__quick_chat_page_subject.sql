-- What the page had open when a quick chat question was asked; see the Postgres V716.
ALTER TABLE quick_chat_ask ADD COLUMN page_subject text;
