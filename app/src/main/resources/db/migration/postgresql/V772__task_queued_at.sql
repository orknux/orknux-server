-- When a task began waiting for a free place among the server's agent turns
-- (Admin, Settings, Bulkheads), or null while it is not waiting for one. Issue #41.
-- It is the task's place in the queue: first in, first out is oldest queued_at first.
-- Nullable, so the migration is additive and an older jar ignores it.
ALTER TABLE task ADD COLUMN queued_at TIMESTAMPTZ;
