-- See the Postgres V714: the workspace's Reddit app, what a REDDIT feed source
-- reads, and a post's thread, points and comment count on its item.
--
-- SQLite cannot change a CHECK in place, so feed_source is built again with the
-- wider ones, by SQLite's own procedure for a table other tables point at
-- (https://sqlite.org/lang_altertable.html#otheralter): foreign keys off, so
-- dropping the old table does not cascade through feed_item; the new one renamed
-- into its place. Off has no effect inside a transaction, which is why this
-- script runs outside one (the .conf beside it).

PRAGMA foreign_keys = OFF;

-- A savepoint rather than BEGIN, which Flyway's SQLite parser reads as the start of a trigger body.
SAVEPOINT feed_reddit_source;

CREATE TABLE workspace_reddit (
    workspace_id              INTEGER       NOT NULL PRIMARY KEY,
    client_id                 VARCHAR(200),
    client_secret             VARCHAR(4000),
    client_secret_variable_id BIGINT,
    last_modified_at          TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_modified_by          VARCHAR(120)  NOT NULL DEFAULT 'orknux',
    CONSTRAINT ck_workspace_reddit_secret CHECK (client_secret_variable_id IS NULL OR client_secret IS NULL),
    constraint workspace_reddit_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

CREATE TABLE feed_source_new (
    id              INTEGER PRIMARY KEY,
    workspace_id    BIGINT        NOT NULL,
    kind            VARCHAR(16)   NOT NULL,
    name            VARCHAR(200)  NOT NULL,
    url             VARCHAR(2000),
    site_url        VARCHAR(2000),
    workflow_id     BIGINT,
    last_fetched_at TIMESTAMP,
    last_error      VARCHAR(1000),
    created_by      VARCHAR(255)  NOT NULL,
    created_at      TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    fetch_minutes   INTEGER,
    search_query    VARCHAR(500),
    search_news     BOOLEAN       NOT NULL DEFAULT FALSE,
    reddit_target   VARCHAR(300),
    reddit_query    VARCHAR(500),
    reddit_sort     VARCHAR(8),
    reddit_time     VARCHAR(8),
    reddit_nsfw     BOOLEAN       NOT NULL DEFAULT FALSE,
    CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH', 'REDDIT')),
    CONSTRAINT ck_feed_source_shape CHECK (
        (kind = 'RSS' AND url IS NOT NULL)
        OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
        OR (kind = 'SEARCH' AND search_query IS NOT NULL)
        OR (kind = 'REDDIT' AND (reddit_target IS NOT NULL OR reddit_query IS NOT NULL))
    ),
    constraint feed_source_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

INSERT INTO feed_source_new (id, workspace_id, kind, name, url, site_url, workflow_id, last_fetched_at, last_error,
                             created_by, created_at, fetch_minutes, search_query, search_news)
    SELECT id, workspace_id, kind, name, url, site_url, workflow_id, last_fetched_at, last_error,
           created_by, created_at, fetch_minutes, search_query, search_news
    FROM feed_source;

DROP TABLE feed_source;
ALTER TABLE feed_source_new RENAME TO feed_source;

CREATE INDEX idx_feed_source_workspace ON feed_source (workspace_id);
CREATE INDEX idx_feed_source_workflow ON feed_source (workflow_id);

ALTER TABLE feed_item ADD COLUMN discussion_url VARCHAR(2000);
ALTER TABLE feed_item ADD COLUMN points INTEGER;
ALTER TABLE feed_item ADD COLUMN comment_count INTEGER;

RELEASE feed_reddit_source;

PRAGMA foreign_keys = ON;
