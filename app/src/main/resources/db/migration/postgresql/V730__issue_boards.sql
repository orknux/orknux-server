-- Boards: a workspace's issues as columns of cards, one column per status,
-- holding what a query asks for - written the way Jira's JQL is
-- (IssueQuery). A board is the query and its name; the cards are whatever
-- the query finds when it is opened, so a board is never out of date.
CREATE TABLE issue_board (
    id           BIGSERIAL PRIMARY KEY,
    workspace_id BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    name         VARCHAR(120) NOT NULL,
    query        TEXT         NOT NULL DEFAULT '',
    created_by   VARCHAR(120) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_issue_board_name UNIQUE (workspace_id, name)
);
CREATE INDEX issue_board_workspace_idx ON issue_board (workspace_id);
