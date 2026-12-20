-- A board's own order of its cards: one row per board and issue holding where
-- the issue stands among the others, as a string that sorts (see IssueRanks) -
-- so moving a card writes one row and no other card is renumbered.
--
-- Additive: a table nothing older reads. An issue with no row here is drawn
-- after the ranked ones of its column, in the board query's order, so every
-- existing board looks as it did until somebody reorders a column.
CREATE TABLE issue_board_rank (
    id        BIGSERIAL PRIMARY KEY,
    board_id  BIGINT       NOT NULL REFERENCES issue_board (id) ON DELETE CASCADE,
    issue_id  BIGINT       NOT NULL REFERENCES workspace_issue (id) ON DELETE CASCADE,
    rank_key  VARCHAR(255) NOT NULL,
    CONSTRAINT uq_issue_board_rank UNIQUE (board_id, issue_id)
);
CREATE INDEX issue_board_rank_issue_idx ON issue_board_rank (issue_id);
