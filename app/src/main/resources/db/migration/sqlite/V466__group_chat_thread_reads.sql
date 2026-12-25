-- SQLite twin of Postgres V787.
-- How far each person has read the threads of a channel, so a message can say
-- beside its "5 replies" how many of them are new to whoever is looking.
--
-- group_chat_member.read_index cannot say it: it covers the whole channel, and
-- looking at the channel moves it past replies in a thread nobody opened.
--
-- threads_from is where a person's threads begin to count: a reply at that
-- place or after it is new until its thread is opened. What was read in the
-- channel before this came is not made new again, so it starts at seen.
--
-- Additive: a column with a default and a new table; the rollback floor stays.
ALTER TABLE group_chat_member ADD COLUMN threads_from INTEGER NOT NULL DEFAULT 0;
UPDATE group_chat_member SET threads_from = seen WHERE user_id IS NOT NULL;

CREATE TABLE group_chat_thread_read (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    group_chat_id INTEGER      NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    user_id       VARCHAR(120) NOT NULL,
    -- The message that opened the thread, and the newest message of it that was read, by their places in the channel.
    root_index    INTEGER      NOT NULL,
    read_index    INTEGER      NOT NULL,
    CONSTRAINT uq_group_chat_thread_read UNIQUE (group_chat_id, user_id, root_index)
);
