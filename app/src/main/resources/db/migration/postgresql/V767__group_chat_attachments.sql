-- Pictures and files attached to a channel message.
--
-- The same store as a chat's: a channel's file is a chat_attachment row whose
-- bytes AttachmentStore keeps, and one more column says which channel it was
-- sent to. message_index (V355) already says which message of a thread it came
-- with, so a file belongs to a channel when group_chat_id is set - and then the
-- channel's members, not the uploader, decide who may fetch it. A file not yet
-- sent has neither, as a chat's has no chat yet, and stays its uploader's.
--
-- Deleted with the channel by the foreign key; the bytes are removed by
-- GroupChats.delete, which is the only thing that knows where they are.
-- Additive - one nullable column - so an older jar still starts on it.
ALTER TABLE chat_attachment ADD COLUMN group_chat_id BIGINT REFERENCES group_chat (id) ON DELETE CASCADE;
CREATE INDEX idx_chat_attachment_group_chat ON chat_attachment (group_chat_id);
