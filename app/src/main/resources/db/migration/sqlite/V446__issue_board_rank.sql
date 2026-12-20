-- A board's own order of its cards; see the Postgres V767.
CREATE TABLE issue_board_rank (
    id        INTEGER PRIMARY KEY AUTOINCREMENT,
    board_id  INTEGER      NOT NULL REFERENCES issue_board (id) ON DELETE CASCADE,
    issue_id  INTEGER      NOT NULL REFERENCES workspace_issue (id) ON DELETE CASCADE,
    rank_key  VARCHAR(255) NOT NULL,
    CONSTRAINT uq_issue_board_rank UNIQUE (board_id, issue_id)
);
CREATE INDEX issue_board_rank_issue_idx ON issue_board_rank (issue_id);
