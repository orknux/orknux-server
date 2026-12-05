-- See the Postgres V711: a feed source that is a web search, its query and
-- whether it asks for news only, and both CHECKs widened by the new kind.
--
-- SQLite cannot change a CHECK in place, so feed_source is built again with the
-- wider ones, by SQLite's own procedure for a table other tables point at
-- (https://sqlite.org/lang_altertable.html#otheralter): foreign keys off, so
-- dropping the old table does not cascade through feed_item, which points at
-- it; the new one renamed into its place. Off has no effect inside a
-- transaction, which is why this script runs outside one (the .conf beside it).

PRAGMA foreign_keys = OFF;

-- A savepoint rather than BEGIN, which Flyway's SQLite parser reads as the start of a trigger body.
SAVEPOINT feed_search_source;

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
    CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH')),
    CONSTRAINT ck_feed_source_shape CHECK (
        (kind = 'RSS' AND url IS NOT NULL)
        OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
        OR (kind = 'SEARCH' AND search_query IS NOT NULL)
    ),
    constraint feed_source_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

INSERT INTO feed_source_new (id, workspace_id, kind, name, url, site_url, workflow_id, last_fetched_at, last_error,
                             created_by, created_at, fetch_minutes)
    SELECT id, workspace_id, kind, name, url, site_url, workflow_id, last_fetched_at, last_error,
           created_by, created_at, fetch_minutes
    FROM feed_source;

DROP TABLE feed_source;
ALTER TABLE feed_source_new RENAME TO feed_source;

CREATE INDEX idx_feed_source_workspace ON feed_source (workspace_id);
CREATE INDEX idx_feed_source_workflow ON feed_source (workflow_id);

RELEASE feed_search_source;

PRAGMA foreign_keys = ON;
