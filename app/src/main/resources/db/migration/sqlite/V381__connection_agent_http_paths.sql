-- Whether an agent granted a connection may call it through the HTTP tools at a
-- path of its own. Off for every connection there is. Postgres V702.

ALTER TABLE workspace_connection ADD COLUMN agent_http_paths BOOLEAN NOT NULL DEFAULT FALSE;
