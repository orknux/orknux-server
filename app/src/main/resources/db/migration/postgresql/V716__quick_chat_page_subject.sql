-- What the page had open when a quick chat question was asked - an article in
-- the reading pane - as JSON. Nullable and additive: an older jar ignores it.
ALTER TABLE quick_chat_ask ADD COLUMN page_subject text;
