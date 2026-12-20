-- See the Postgres history's V770: the rounds begun in a task's turn in progress.
ALTER TABLE task ADD COLUMN turn_rounds INTEGER;
