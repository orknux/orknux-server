-- Which HTTP methods an agent's call through a connection may use. Postgres V703.

ALTER TABLE workspace_connection ADD COLUMN agent_http_methods VARCHAR(64) NOT NULL DEFAULT 'GET,HEAD';
