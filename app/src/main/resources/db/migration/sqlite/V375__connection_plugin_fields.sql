-- The values a plugin's kind of connection declares fields for. Additive.
CREATE TABLE workspace_connection_field
(
    workspace_connection_id integer       not null,
    position                integer       not null,
    name                    varchar(64)   not null,
    value                   varchar(1000) not null,
    primary key (workspace_connection_id, position),
    constraint workspace_connection_field_connection_fkey FOREIGN KEY (workspace_connection_id) REFERENCES workspace_connection(id) ON DELETE CASCADE
);
