-- See the Postgres history's V764: a finished goal the person has put away.
ALTER TABLE chat_goal ADD COLUMN dismissed_at TIMESTAMP;
