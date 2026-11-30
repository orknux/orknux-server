-- See the Postgres V701: a webhook trigger no longer has to name an expected
-- object.
--
-- SQLite cannot change a CHECK in place, so workflow_trigger is built again
-- with the wider one, by SQLite's own procedure for a table other tables point
-- at (https://sqlite.org/lang_altertable.html#otheralter): foreign keys off, so
-- dropping the old table does not cascade through trigger_firing,
-- workflow_trigger_watch and workflow_node; the new one renamed into its place.
-- Off has no effect inside a transaction, which is why this script runs outside
-- one (the .conf beside it).

PRAGMA foreign_keys = OFF;

-- A savepoint rather than BEGIN, which Flyway's SQLite parser reads as the start of a trigger body.
SAVEPOINT webhook_expected_object_optional;

CREATE TABLE workflow_trigger_new
(
    id                           integer not null primary key autoincrement,
    workspace_id                 integer not null,
    name                         varchar(255) not null,
    type                         varchar(24) not null,
    connection_id                integer,
    action                       varchar(32),
    cron                         varchar(120),
    timezone                     varchar(64),
    enabled                      boolean not null default true,
    last_fired_at                timestamp,
    payload                      text,
    condition_id                 integer,
    icon                         varchar(40),
    webhook_path                 varchar(120),
    object_id                    integer,
    auth_type                    varchar(16) not null default 'NONE',
    auth_function_id             integer,
    workflow_id                  integer,
    last_firing_at               TIMESTAMP,
    constraint ck_workflow_trigger_action CHECK (((action IS NULL) OR ((action) IN ('MENTION', 'REPLY', 'MESSAGE', 'ISSUE_CREATED', 'ISSUE_UPDATED')))),
    constraint ck_workflow_trigger_auth CHECK ((((auth_type) IN ('NONE', 'FUNCTION')) AND (((auth_type) != 'FUNCTION') OR (auth_function_id IS NOT NULL)))),
    constraint ck_workflow_trigger_shape CHECK ((workflow_id IS NOT NULL) OR (((((type) = 'INCOMING_CONNECTION') AND (connection_id IS NOT NULL) AND (action IS NOT NULL)) OR (((type) = 'SCHEDULED') AND (cron IS NOT NULL)) OR (((type) = 'WEBHOOK') AND (webhook_path IS NOT NULL))))),
    constraint ck_workflow_trigger_type CHECK (((type) IN ('INCOMING_CONNECTION', 'SCHEDULED', 'WEBHOOK'))),
    constraint workflow_trigger_auth_function_id_fkey FOREIGN KEY (auth_function_id) REFERENCES workflow_function(id),
    constraint workflow_trigger_condition_id_fkey FOREIGN KEY (condition_id) REFERENCES workflow_condition(id),
    constraint workflow_trigger_team_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE,
    constraint workflow_trigger_workflow_id_fkey FOREIGN KEY (workflow_id) REFERENCES workflow(id) ON DELETE CASCADE
);

INSERT INTO workflow_trigger_new (id, workspace_id, name, type, connection_id, action, cron, timezone, enabled, last_fired_at, payload, condition_id, icon, webhook_path, object_id, auth_type, auth_function_id, workflow_id, last_firing_at)
SELECT id, workspace_id, name, type, connection_id, action, cron, timezone, enabled, last_fired_at, payload, condition_id, icon, webhook_path, object_id, auth_type, auth_function_id, workflow_id, last_firing_at FROM workflow_trigger;

DROP TABLE workflow_trigger;

ALTER TABLE workflow_trigger_new RENAME TO workflow_trigger;

CREATE INDEX idx_workflow_trigger_connection ON workflow_trigger (connection_id, action) WHERE enabled;

CREATE INDEX idx_workflow_trigger_workspace ON workflow_trigger (workspace_id);

CREATE UNIQUE INDEX uk_workflow_trigger_webhook_path ON workflow_trigger (webhook_path) WHERE (webhook_path IS NOT NULL);

CREATE UNIQUE INDEX uk_workflow_trigger_name_shared ON workflow_trigger (workspace_id, name) WHERE workflow_id IS NULL;

CREATE INDEX idx_workflow_trigger_auth_function_id ON workflow_trigger (auth_function_id);

CREATE INDEX idx_workflow_trigger_condition_id ON workflow_trigger (condition_id);

RELEASE webhook_expected_object_optional;

PRAGMA foreign_keys = ON;
