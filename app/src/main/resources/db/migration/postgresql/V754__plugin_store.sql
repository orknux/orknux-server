-- A plugin's own data, kept between calls in each workspace (orknux.store,
-- under PLUGIN_STORE): one space per plugin per workspace. And the Slack thread
-- a Slack-started conversation answers in, so a plugin can tell which thread it
-- is posting from (orknux.session.origin()).
--
-- Additive - a new table, a nullable column - so the rollback floor stays.
CREATE TABLE plugin_store (
    plugin_key   VARCHAR(120) NOT NULL,
    workspace_id BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    store_key    VARCHAR(400) NOT NULL,
    value        TEXT         NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (plugin_key, workspace_id, store_key)
);

ALTER TABLE session_slack_requester ADD COLUMN thread_ts VARCHAR(40);
