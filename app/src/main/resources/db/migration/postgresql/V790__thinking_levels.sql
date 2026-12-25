-- A model's thinking levels as somebody listed them, and the one a task was started at. Issue #149.
--
-- reasoning_levels: least thinking first, separated by commas; null is the provider's own list.
-- task.reasoning_effort: a level, or 'default' where neither the agent nor whoever started it chose one. Null is a task
-- from before this, which reads its agent's as it did.
--
-- Additive: nullable columns; the rollback floor stays.
ALTER TABLE llm_model ADD COLUMN reasoning_levels VARCHAR(255);
ALTER TABLE task ADD COLUMN reasoning_effort VARCHAR(16);
