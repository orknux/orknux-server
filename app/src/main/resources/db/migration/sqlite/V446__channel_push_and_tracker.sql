-- SQLite twin of Postgres V767: the push cursor of a channel per member and client, and the link to the tracker.
CREATE TABLE group_chat_delivery (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    group_chat_id  INTEGER      NOT NULL REFERENCES group_chat (id) ON DELETE CASCADE,
    user_id        VARCHAR(120) NOT NULL,
    client         VARCHAR(16)  NOT NULL,
    delivered      INTEGER      NOT NULL,
    updated_at     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_group_chat_delivery UNIQUE (group_chat_id, user_id, client)
);
CREATE INDEX group_chat_delivery_user_idx ON group_chat_delivery (user_id, client);

ALTER TABLE group_chat ADD COLUMN tracker_linked BOOLEAN NOT NULL DEFAULT FALSE;
