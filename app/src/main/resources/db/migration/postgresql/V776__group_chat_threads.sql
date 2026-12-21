-- Threads in channels: a message of a channel may be a reply under another.
--
-- A reply is an ordinary line of the channel's thread - the words stay in
-- Spring AI's store, a message is still known by its place - and this says which
-- line it hangs under: the place of the message that opened the thread. Null is
-- a message of the channel itself, which every line there is already. One level
-- only: a reply to a reply is stored under the same parent.
--
-- No foreign key: the parent is (group_chat_id, message_index), and the thread is
-- only ever appended to, so the place it names holds for the life of the channel.
-- Additive - a nullable column - so an older jar still starts on it.
ALTER TABLE group_chat_line ADD COLUMN parent_index INTEGER;
CREATE INDEX group_chat_line_parent_idx ON group_chat_line (group_chat_id, parent_index);
