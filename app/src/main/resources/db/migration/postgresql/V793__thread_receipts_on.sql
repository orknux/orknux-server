-- Shown by default, and in the channels there already are, whose members had not been able to choose it before V792 (#160).
ALTER TABLE group_chat ALTER COLUMN thread_receipts SET DEFAULT TRUE;
UPDATE group_chat SET thread_receipts = TRUE;
