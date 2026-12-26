-- Shown by default, and in the channels there already are, whose members had not been able to choose it before V471 (#160).
-- The column's own default stays: SQLite cannot change one, and every channel is written with a value.
UPDATE group_chat SET thread_receipts = TRUE;
