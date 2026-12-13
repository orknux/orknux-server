-- SQLite twin of Postgres V742.
-- Direct conversations: a group chat of exactly two people, listed among a
-- person's Chats rather than among Channels, and titled for each of the two
-- with the other's name.
--
-- direct_pair is the two usernames, lower-cased, sorted and joined with '|';
-- null on a channel. It is what makes "start a conversation with Bob" reopen
-- the one already there rather than start a second: unique per workspace, and
-- a unique constraint lets any number of nulls through on both engines.
--
-- group_chat_member.hidden is one person's "Hide conversation": it leaves the
-- list of whoever hid it, and comes back when somebody writes in it again or
-- they start it again. The other person keeps it either way.
--
-- Additive: a nullable column, a column with a default and a unique index; the
-- rollback floor stays.
ALTER TABLE group_chat ADD COLUMN direct_pair VARCHAR(250);
CREATE UNIQUE INDEX uq_group_chat_direct_pair ON group_chat (workspace_id, direct_pair);

ALTER TABLE group_chat_member ADD COLUMN hidden BOOLEAN NOT NULL DEFAULT FALSE;
