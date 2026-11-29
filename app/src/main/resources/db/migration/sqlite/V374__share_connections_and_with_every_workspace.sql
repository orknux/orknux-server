-- See the Postgres V695. SQLite cannot widen a CHECK in place, so
-- workspace_share is rebuilt with the wider one, rows and index kept.
PRAGMA foreign_keys = OFF;

CREATE TABLE workspace_share_new (
    id                    INTEGER PRIMARY KEY,
    owner_workspace_id    BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    grantee_workspace_id  BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    kind                  VARCHAR(32)  NOT NULL,
    component_id          BIGINT       NOT NULL,
    created_at            TIMESTAMP    NOT NULL,
    created_by            VARCHAR(255) NOT NULL,
    CONSTRAINT ck_workspace_share_kind CHECK (kind IN ('VARIABLE_CATALOG', 'MODEL_PROVIDER', 'CONNECTION')),
    CONSTRAINT ck_workspace_share_other CHECK (owner_workspace_id <> grantee_workspace_id),
    CONSTRAINT uq_workspace_share UNIQUE (grantee_workspace_id, kind, component_id)
);

INSERT INTO workspace_share_new (id, owner_workspace_id, grantee_workspace_id, kind, component_id, created_at, created_by)
SELECT id, owner_workspace_id, grantee_workspace_id, kind, component_id, created_at, created_by FROM workspace_share;

DROP TABLE workspace_share;
ALTER TABLE workspace_share_new RENAME TO workspace_share;
CREATE INDEX idx_workspace_share_owner ON workspace_share (owner_workspace_id);

CREATE TABLE workspace_share_everyone (
    id                  INTEGER PRIMARY KEY,
    owner_workspace_id  BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    kind                VARCHAR(32)  NOT NULL,
    component_id        BIGINT       NOT NULL,
    created_at          TIMESTAMP    NOT NULL,
    created_by          VARCHAR(255) NOT NULL,
    CONSTRAINT ck_workspace_share_everyone_kind CHECK (kind IN ('VARIABLE_CATALOG', 'MODEL_PROVIDER', 'CONNECTION')),
    CONSTRAINT uq_workspace_share_everyone UNIQUE (kind, component_id)
);

CREATE INDEX idx_workspace_share_everyone_owner ON workspace_share_everyone (owner_workspace_id);

PRAGMA foreign_keys = ON;
