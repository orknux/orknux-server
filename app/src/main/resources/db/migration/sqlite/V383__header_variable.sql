-- A connection's header may read a workspace variable. Postgres V704.

ALTER TABLE workspace_connection_header ADD COLUMN variable_id INTEGER;
ALTER TABLE mcp_server_header ADD COLUMN variable_id INTEGER;
