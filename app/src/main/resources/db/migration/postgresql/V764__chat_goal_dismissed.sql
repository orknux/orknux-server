-- A finished goal the person has put away: the chat no longer draws its card.
-- Nullable, so the migration is additive and an older jar ignores it.
ALTER TABLE chat_goal ADD COLUMN dismissed_at TIMESTAMPTZ;
