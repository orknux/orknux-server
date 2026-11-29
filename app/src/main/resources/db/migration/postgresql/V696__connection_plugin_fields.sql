-- The values a plugin's kind of connection declares fields for: GitHub's default
-- organization, beside the address and the token. Additive.
CREATE TABLE workspace_connection_field
(
    workspace_connection_id BIGINT        NOT NULL REFERENCES workspace_connection (id) ON DELETE CASCADE,
    position                INTEGER       NOT NULL,
    name                    VARCHAR(64)   NOT NULL,
    value                   VARCHAR(1000) NOT NULL,
    PRIMARY KEY (workspace_connection_id, position)
);
