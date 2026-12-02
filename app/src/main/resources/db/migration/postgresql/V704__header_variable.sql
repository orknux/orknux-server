-- A connection's header may read a workspace variable rather than hold a typed
-- value. The MCP server's header table shares the embeddable, so it has the
-- column too, unused for now. Additive, so an older jar still starts.

ALTER TABLE workspace_connection_header ADD COLUMN variable_id BIGINT;
ALTER TABLE mcp_server_header ADD COLUMN variable_id BIGINT;
