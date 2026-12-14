-- SQLite twin of Postgres V746.
-- A variable catalog kept in step with a HashiCorp Vault KV secret: each key of
-- the secret is one of the catalog's secrets, added, changed and removed as
-- Vault's are. One source per catalog, keyed by it.
--
-- secret is the token, or the AppRole's secret id, encrypted like every
-- credential (SecretConverter). role is the AppRole's role id or the
-- Kubernetes role; auth_mount is where that login is mounted.
--
-- synced_from marks a variable a sync made - VAULT, or FILES for the secrets an
-- operator mounts as files (file_secret_rule says where each goes) - which is
-- what that sync may change or remove; one made by hand is never touched.
--
-- file_secret_rule is installation-wide and ordered: the first rule matching a
-- file's path decides its workspace, catalog and name, either by a regular
-- expression and three replacement templates, or by a TypeScript function the
-- browser compiled, kept as both texts like every function's.
--
-- Additive: a new table and a column with a default; the rollback floor stays.
CREATE TABLE variable_catalog_vault (
    catalog_id     INTEGER PRIMARY KEY REFERENCES variable_catalog (id) ON DELETE CASCADE,
    workspace_id   INTEGER       NOT NULL,
    address        VARCHAR(500)  NOT NULL,
    namespace      VARCHAR(200),
    mount          VARCHAR(200)  NOT NULL,
    path           VARCHAR(500)  NOT NULL,
    kv_version     INTEGER       NOT NULL DEFAULT 2,
    auth_method    VARCHAR(16)   NOT NULL,
    role           VARCHAR(200),
    auth_mount     VARCHAR(200),
    secret         VARCHAR(4000),
    last_tried_at  TIMESTAMP,
    last_synced_at TIMESTAMP,
    last_error     VARCHAR(1000),
    created_at     TIMESTAMP     NOT NULL,
    created_by     VARCHAR(120)  NOT NULL,
    CONSTRAINT ck_variable_catalog_vault_auth CHECK (auth_method IN ('TOKEN', 'APPROLE', 'KUBERNETES')),
    CONSTRAINT ck_variable_catalog_vault_kv CHECK (kv_version IN (1, 2))
);

CREATE INDEX idx_variable_catalog_vault_workspace ON variable_catalog_vault (workspace_id);

ALTER TABLE workspace_variable ADD COLUMN synced_from VARCHAR(16)
    CONSTRAINT ck_workspace_variable_synced_from CHECK (synced_from IN ('VAULT', 'FILES'));

CREATE TABLE file_secret_rule (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    position       INTEGER       NOT NULL,
    kind           VARCHAR(16)   NOT NULL,
    pattern        VARCHAR(1000),
    workspace      VARCHAR(300),
    catalog        VARCHAR(300),
    name           VARCHAR(300),
    script         TEXT,
    script_js      TEXT,
    created_at     TIMESTAMP   NOT NULL,
    created_by     VARCHAR(120)  NOT NULL,
    CONSTRAINT ck_file_secret_rule_kind CHECK (kind IN ('REGEX', 'SCRIPT'))
);
