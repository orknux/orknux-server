-- Which HTTP methods an agent's call through a connection may use. Reading
-- only for every connection there is. Additive, so an older jar still starts.

ALTER TABLE workspace_connection ADD COLUMN agent_http_methods VARCHAR(64) NOT NULL DEFAULT 'GET,HEAD';
