-- SQLite twin of Postgres V762.
-- Where a model's prices came from, when Orknux filled them in rather than
-- somebody typing them; see the Postgres migration for what each column holds.
ALTER TABLE llm_model ADD COLUMN prices_from VARCHAR(120);
ALTER TABLE llm_model ADD COLUMN prices_filled VARCHAR(120);
ALTER TABLE llm_model ADD COLUMN prices_checked VARCHAR(80);
