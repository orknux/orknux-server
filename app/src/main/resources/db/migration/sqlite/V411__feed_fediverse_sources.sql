-- See the Postgres V732: what a MASTODON or a LEMMY feed source reads, and
-- both feed_source CHECKs widened by the two kinds; REDDIT stays allowed, so an
-- installation's Reddit sources are kept and shown as no longer read.
--
-- SQLite cannot change a CHECK in place, so feed_source is built again with the
-- wider ones, by SQLite's own procedure for a table other tables point at
-- (https://sqlite.org/lang_altertable.html#otheralter), as V393 did: foreign
-- keys off, so dropping the old table does not cascade through feed_item; the
-- new one renamed into its place. Off has no effect inside a transaction, which
-- is why this script runs outside one (the .conf beside it). Every column is
-- copied - the reddit_* ones and connection_id too, which an older jar rolled
-- back to still reads.

PRAGMA foreign_keys = OFF;

-- A savepoint rather than BEGIN, which Flyway's SQLite parser reads as the start of a trigger body.
SAVEPOINT feed_fediverse_sources;

CREATE TABLE feed_source_new (
    id                 INTEGER PRIMARY KEY,
    workspace_id       BIGINT        NOT NULL,
    kind               VARCHAR(16)   NOT NULL,
    name               VARCHAR(200)  NOT NULL,
    url                VARCHAR(2000),
    site_url           VARCHAR(2000),
    workflow_id        BIGINT,
    last_fetched_at    TIMESTAMP,
    last_error         VARCHAR(1000),
    created_by         VARCHAR(255)  NOT NULL,
    created_at         TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    fetch_minutes      INTEGER,
    search_query       VARCHAR(500),
    search_news        BOOLEAN       NOT NULL DEFAULT FALSE,
    reddit_target      VARCHAR(300),
    reddit_query       VARCHAR(500),
    reddit_sort        VARCHAR(8),
    reddit_time        VARCHAR(8),
    reddit_nsfw        BOOLEAN       NOT NULL DEFAULT FALSE,
    connection_id      BIGINT,
    fediverse_instance VARCHAR(300),
    fediverse_target   VARCHAR(300),
    mastodon_timeline  VARCHAR(16),
    lemmy_sort         VARCHAR(16),
    CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH', 'REDDIT', 'MASTODON', 'LEMMY')),
    CONSTRAINT ck_feed_source_shape CHECK (
        (kind = 'RSS' AND url IS NOT NULL)
        OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
        OR (kind = 'SEARCH' AND search_query IS NOT NULL)
        OR (kind = 'REDDIT' AND (reddit_target IS NOT NULL OR reddit_query IS NOT NULL))
        OR (kind = 'MASTODON' AND fediverse_instance IS NOT NULL AND mastodon_timeline IS NOT NULL)
        OR (kind = 'LEMMY' AND fediverse_instance IS NOT NULL AND fediverse_target IS NOT NULL)
    ),
    constraint feed_source_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

INSERT INTO feed_source_new (id, workspace_id, kind, name, url, site_url, workflow_id, last_fetched_at, last_error,
                             created_by, created_at, fetch_minutes, search_query, search_news,
                             reddit_target, reddit_query, reddit_sort, reddit_time, reddit_nsfw, connection_id)
    SELECT id, workspace_id, kind, name, url, site_url, workflow_id, last_fetched_at, last_error,
           created_by, created_at, fetch_minutes, search_query, search_news,
           reddit_target, reddit_query, reddit_sort, reddit_time, reddit_nsfw, connection_id
    FROM feed_source;

DROP TABLE feed_source;
ALTER TABLE feed_source_new RENAME TO feed_source;

CREATE INDEX idx_feed_source_workspace ON feed_source (workspace_id);
CREATE INDEX idx_feed_source_workflow ON feed_source (workflow_id);

RELEASE feed_fediverse_sources;

PRAGMA foreign_keys = ON;
