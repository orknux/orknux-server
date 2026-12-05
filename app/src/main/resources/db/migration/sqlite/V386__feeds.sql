-- See the Postgres V707: feed sources, their items, what each person has read
-- or bookmarked, the summaries kept per item, and the workflow output.
CREATE TABLE feed_source (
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
    CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW')),
    CONSTRAINT ck_feed_source_shape CHECK (
        (kind = 'RSS' AND url IS NOT NULL) OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
    ),
    constraint feed_source_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

CREATE INDEX idx_feed_source_workspace ON feed_source (workspace_id);
CREATE INDEX idx_feed_source_workflow ON feed_source (workflow_id);

CREATE TABLE feed_item (
    id           INTEGER PRIMARY KEY,
    source_id    BIGINT        NOT NULL,
    workspace_id BIGINT        NOT NULL,
    guid         VARCHAR(1000) NOT NULL,
    title        VARCHAR(1000) NOT NULL,
    link         VARCHAR(2000),
    summary      TEXT,
    content      TEXT,
    author       VARCHAR(300),
    image_url    VARCHAR(2000),
    published_at TIMESTAMP     NOT NULL,
    fetched_at   TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    article      TEXT,
    article_text TEXT,
    CONSTRAINT uq_feed_item_guid UNIQUE (source_id, guid),
    constraint feed_item_source_id_fkey FOREIGN KEY (source_id) REFERENCES feed_source(id) ON DELETE CASCADE
);

CREATE INDEX idx_feed_item_workspace ON feed_item (workspace_id, published_at);
CREATE INDEX idx_feed_item_source ON feed_item (source_id, published_at);

CREATE TABLE feed_item_state (
    item_id    BIGINT       NOT NULL,
    user_name  VARCHAR(255) NOT NULL,
    read_at    TIMESTAMP,
    bookmarked BOOLEAN      NOT NULL DEFAULT FALSE,
    PRIMARY KEY (item_id, user_name),
    constraint feed_item_state_item_id_fkey FOREIGN KEY (item_id) REFERENCES feed_item(id) ON DELETE CASCADE
);

CREATE TABLE feed_item_summary (
    id          INTEGER PRIMARY KEY,
    item_id     BIGINT       NOT NULL,
    answered_by VARCHAR(64)  NOT NULL,
    language    VARCHAR(8)   NOT NULL,
    summary     TEXT         NOT NULL,
    created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_feed_item_summary UNIQUE (item_id, answered_by, language),
    constraint feed_item_summary_item_id_fkey FOREIGN KEY (item_id) REFERENCES feed_item(id) ON DELETE CASCADE
);

ALTER TABLE workflow_node ADD COLUMN workflow_output BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE execution_step ADD COLUMN workflow_output BOOLEAN;
ALTER TABLE workflow_execution ADD COLUMN output TEXT;
