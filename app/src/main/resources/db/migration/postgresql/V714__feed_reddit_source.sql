-- Reddit as a feed source, through Reddit's own OAuth API.
--
-- workspace_reddit holds the workspace's Reddit app - a client id, and its
-- secret as its own encrypted copy or a reference to a workspace variable
-- secret, never both (the rule every secret field follows since #244).
--
-- feed_source gains what a REDDIT source reads: reddit_target ("r/LocalLLaMA",
-- "u/name", or null for a search of all of Reddit), reddit_query for a search,
-- the sort and its time range, and whether NSFW posts are kept. feed_item gains
-- the thread a post is discussed in - Open original goes there while the entry's
-- link is the article a link post points at - and its points and comment count.
--
-- Additive: a new table, nullable columns and columns with defaults, and both
-- feed_source CHECKs widened by the new kind.
CREATE TABLE workspace_reddit (
    workspace_id              BIGINT        NOT NULL PRIMARY KEY REFERENCES workspace (id) ON DELETE CASCADE,
    client_id                 VARCHAR(200),
    client_secret             VARCHAR(4000),
    client_secret_variable_id BIGINT,
    last_modified_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    last_modified_by          VARCHAR(120)  NOT NULL DEFAULT 'orknux',
    CONSTRAINT ck_workspace_reddit_secret CHECK (client_secret_variable_id IS NULL OR client_secret IS NULL)
);

COMMENT ON COLUMN workspace_reddit.client_secret IS
    'Encrypted with the installation secret key; never read back to a screen.';

ALTER TABLE feed_source ADD COLUMN reddit_target VARCHAR(300);
ALTER TABLE feed_source ADD COLUMN reddit_query VARCHAR(500);
ALTER TABLE feed_source ADD COLUMN reddit_sort VARCHAR(8);
ALTER TABLE feed_source ADD COLUMN reddit_time VARCHAR(8);
ALTER TABLE feed_source ADD COLUMN reddit_nsfw BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_kind;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH', 'REDDIT'));

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_shape;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_shape CHECK (
    (kind = 'RSS' AND url IS NOT NULL)
    OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
    OR (kind = 'SEARCH' AND search_query IS NOT NULL)
    OR (kind = 'REDDIT' AND (reddit_target IS NOT NULL OR reddit_query IS NOT NULL))
);

ALTER TABLE feed_item ADD COLUMN discussion_url VARCHAR(2000);
ALTER TABLE feed_item ADD COLUMN points INTEGER;
ALTER TABLE feed_item ADD COLUMN comment_count INTEGER;
