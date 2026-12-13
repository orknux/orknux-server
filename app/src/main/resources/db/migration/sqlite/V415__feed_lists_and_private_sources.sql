-- See the Postgres V736: feed_source.shared, TRUE for every source there is
-- now and for whatever an older jar adds, and each person's lists of sources
-- in feed_list and feed_list_source.
--
-- The column is added in place - SQLite takes ADD COLUMN with a constant
-- default - so feed_source is not built again. The foreign keys and their
-- ON DELETE CASCADE are the Postgres ones: a removed workspace takes its
-- lists, a removed source and a removed list their placements.
ALTER TABLE feed_source ADD COLUMN shared BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE feed_list (
    id           INTEGER PRIMARY KEY,
    workspace_id BIGINT       NOT NULL,
    user_name    VARCHAR(255) NOT NULL,
    name         VARCHAR(200) NOT NULL,
    is_default   BOOLEAN      NOT NULL DEFAULT FALSE,
    collapsed    BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    constraint feed_list_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

CREATE INDEX idx_feed_list_owner ON feed_list (workspace_id, user_name);
CREATE UNIQUE INDEX uq_feed_list_default ON feed_list (workspace_id, user_name) WHERE is_default;

CREATE TABLE feed_list_source (
    user_name VARCHAR(255) NOT NULL,
    source_id BIGINT       NOT NULL,
    list_id   BIGINT       NOT NULL,
    PRIMARY KEY (user_name, source_id),
    constraint feed_list_source_source_id_fkey FOREIGN KEY (source_id) REFERENCES feed_source(id) ON DELETE CASCADE,
    constraint feed_list_source_list_id_fkey FOREIGN KEY (list_id) REFERENCES feed_list(id) ON DELETE CASCADE
);

CREATE INDEX idx_feed_list_source_list ON feed_list_source (list_id);
CREATE INDEX idx_feed_list_source_source ON feed_list_source (source_id);
