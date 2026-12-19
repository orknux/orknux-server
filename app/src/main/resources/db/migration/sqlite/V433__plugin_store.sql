-- See the Postgres history's V754: a plugin's own data, and a Slack conversation's thread.
CREATE TABLE plugin_store (
    plugin_key   VARCHAR(120) NOT NULL,
    workspace_id INTEGER      NOT NULL,
    store_key    VARCHAR(400) NOT NULL,
    value        TEXT         NOT NULL,
    updated_at   TIMESTAMP    NOT NULL,
    PRIMARY KEY (plugin_key, workspace_id, store_key),
    CONSTRAINT plugin_store_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

ALTER TABLE session_slack_requester ADD COLUMN thread_ts VARCHAR(40);
