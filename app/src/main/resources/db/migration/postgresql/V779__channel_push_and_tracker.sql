-- Agents hear their channels as they happen (#47).
--
-- group_chat_delivery is the cursor of a channel's push: for a member and a
-- client of theirs - their Claude Code session, their Windows app - the place
-- in the thread of the last message handed to it. A message is delivered when
-- it is newer than the cursor and the cursor moves with the delivery, so a
-- client that was away is given what it missed when it asks again and nothing
-- is given twice. No row means the member's client has not heard this channel
-- yet: the first poll or the first message makes it, at that place.
--
-- group_chat.tracker_linked says the channel is where the tracker talks: a
-- claim, a filing and a status change post one short line to it.
--
-- Additive: a new table and a defaulted column; the rollback floor stays.
CREATE TABLE group_chat_delivery (
    id             BIGSERIAL PRIMARY KEY,
    group_chat_id  BIGINT       NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    user_id        VARCHAR(120) NOT NULL,
    client         VARCHAR(16)  NOT NULL,
    delivered      INTEGER      NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_group_chat_delivery UNIQUE (group_chat_id, user_id, client)
);
CREATE INDEX group_chat_delivery_user_idx ON group_chat_delivery (user_id, client);

ALTER TABLE group_chat ADD COLUMN tracker_linked BOOLEAN NOT NULL DEFAULT FALSE;
