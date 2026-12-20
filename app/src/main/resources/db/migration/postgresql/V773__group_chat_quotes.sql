-- Replying to a message by quoting it, as Teams does: a line of a channel may
-- carry the message it answers.
--
-- The quote is two things. A reference - quote_index, the place in the thread
-- of the message answered, which is how a line is addressed everywhere in a
-- group chat and holds for the life of the channel because the thread is only
-- ever appended to - and a snapshot of what that message said then: its
-- author's name, who that was, when it was said and its words (cut to what a
-- card shows). The snapshot is why an original that is later edited does not
-- rewrite what was answered, and why the card can still say whose words they
-- were. Whether the original is still there is read off the reference, not
-- stored: a quote whose place holds no message reads as deleted, and then the
-- snapshot's words are not handed out.
--
-- And deleted_at, the mark a message carries once it has been deleted. Nothing
-- in a channel deletes a message yet; this is where that will be written, and a
-- quote reads it off the original: a card whose original is marked says it was
-- deleted, and hands out none of its words.
--
-- No foreign key: the reference is (group_chat_id, message_index) and
-- the line it names lives in Spring AI's store. Null on every line there is.
-- Additive - seven nullable columns - so an older jar still starts on it.
ALTER TABLE group_chat_line ADD COLUMN quote_index INTEGER;
ALTER TABLE group_chat_line ADD COLUMN quote_user_id VARCHAR(120);
ALTER TABLE group_chat_line ADD COLUMN quote_agent_id BIGINT;
ALTER TABLE group_chat_line ADD COLUMN quote_author VARCHAR(200);
ALTER TABLE group_chat_line ADD COLUMN quote_text TEXT;
ALTER TABLE group_chat_line ADD COLUMN quote_at TIMESTAMPTZ;
ALTER TABLE group_chat_line ADD COLUMN deleted_at TIMESTAMPTZ;
