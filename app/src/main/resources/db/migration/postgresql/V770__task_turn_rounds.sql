-- A task says how far into a turn it is, not only how many turns have ended:
-- the rounds begun in the turn in progress, null when no turn is. Issue #42.
-- Nullable, so the migration is additive and an older jar ignores it.
ALTER TABLE task ADD COLUMN turn_rounds INTEGER;
