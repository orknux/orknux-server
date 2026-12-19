-- SQLite twin of Postgres V760.
-- Read receipts in group chats: the newest message each member has read,
-- and when, so a channel can say under a message who has seen it.
--
-- read_index is the message's place in the thread. For a person it moves when
-- their page shows the latest messages (markGroupChatRead) or when they write;
-- for an agent, when its turn takes the message in - whether it was named, or
-- only judged whether the message was for it and passed. It is not seen: an
-- agent's seen counts what was written into its own session, which a judging
-- call never does. Null where nothing has been read since this column came.
--
-- Additive: two nullable columns; the rollback floor stays.
ALTER TABLE group_chat_member ADD COLUMN read_index INTEGER;
ALTER TABLE group_chat_member ADD COLUMN read_at TIMESTAMP;
