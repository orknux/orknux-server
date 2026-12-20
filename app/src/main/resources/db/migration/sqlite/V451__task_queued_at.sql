-- See the Postgres history's V766: when a task began waiting for a free place, or null.
ALTER TABLE task ADD COLUMN queued_at TIMESTAMP;
