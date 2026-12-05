-- How long a feed summary is, kept per depth as Postgres V709 does. SQLite cannot
-- change a table's UNIQUE constraint in place, so the table is made again with
-- depth in it, every summary written before kept as DETAILED. Nothing refers to
-- this table: it is a cache of answers.
CREATE TABLE feed_item_summary_new (
    id          INTEGER PRIMARY KEY,
    item_id     BIGINT       NOT NULL,
    answered_by VARCHAR(64)  NOT NULL,
    language    VARCHAR(8)   NOT NULL,
    depth       VARCHAR(16)  NOT NULL DEFAULT 'DETAILED',
    summary     TEXT         NOT NULL,
    created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_feed_item_summary UNIQUE (item_id, answered_by, language, depth),
    constraint feed_item_summary_item_id_fkey FOREIGN KEY (item_id) REFERENCES feed_item(id) ON DELETE CASCADE
);

INSERT INTO feed_item_summary_new (id, item_id, answered_by, language, depth, summary, created_at)
    SELECT id, item_id, answered_by, language, 'DETAILED', summary, created_at FROM feed_item_summary;

DROP TABLE feed_item_summary;
ALTER TABLE feed_item_summary_new RENAME TO feed_item_summary;
