-- A task's latest self-reported progress and estimate; older tasks have none.
ALTER TABLE task ADD COLUMN progress_percent INTEGER;
ALTER TABLE task ADD COLUMN progress_note VARCHAR(200);
ALTER TABLE task ADD COLUMN progress_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE task ADD COLUMN expected_finish_at TIMESTAMP WITH TIME ZONE;
