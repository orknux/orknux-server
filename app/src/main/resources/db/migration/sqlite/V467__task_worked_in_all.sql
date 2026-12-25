-- SQLite twin of Postgres V788.
-- How long a task worked before it was last asked to carry on, and how often it
-- was asked to. worked_seconds starts again with each such run, because it is
-- what the time limit is measured against; read beside started_at and
-- finished_at, which span every run and the days between them, it left nothing
-- that said how long the task really worked.
--
-- worked_before_seconds is null where that is not known: a task carried on before
-- this was kept, whose earlier runs were counted and thrown away. How often is
-- read off the line its log has for each.
--
-- Additive: a nullable column and one with a default; the rollback floor stays.
ALTER TABLE task ADD COLUMN worked_before_seconds INTEGER DEFAULT 0;
ALTER TABLE task ADD COLUMN times_carried_on INTEGER NOT NULL DEFAULT 0;
UPDATE task SET times_carried_on = (
    SELECT COUNT(*) FROM llm_session_event e
    WHERE e.session_id = task.session_id AND e.kind = 'SYSTEM' AND e.content = 'The task was asked to carry on.'
) WHERE session_id IS NOT NULL;
UPDATE task SET worked_before_seconds = NULL WHERE times_carried_on > 0;
