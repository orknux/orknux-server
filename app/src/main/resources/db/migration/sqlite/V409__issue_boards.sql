-- Boards over a workspace's issues, each a JQL-style query; see the Postgres V730.
CREATE TABLE issue_board (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    workspace_id INTEGER      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    name         VARCHAR(120) NOT NULL,
    query        TEXT         NOT NULL DEFAULT '',
    created_by   VARCHAR(120) NOT NULL,
    created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_issue_board_name UNIQUE (workspace_id, name)
);
CREATE INDEX issue_board_workspace_idx ON issue_board (workspace_id);
