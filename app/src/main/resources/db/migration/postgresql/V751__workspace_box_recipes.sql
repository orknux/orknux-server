-- Recipes a workspace writes for itself, and what each workspace shows of the
-- recipes on each box.
--
-- A catalog with a workspace_id is that workspace's, and so is every recipe in
-- it; a recipe carries the column too, so its key is unique within its own
-- scope - the installation's recipes among themselves, each workspace's among
-- its own - rather than across every workspace there is.
--
-- A workspace grants catalogs to a box and marks recipes on it in the two
-- workspace_box_recipe_* tables: its own catalogs always, and the
-- installation's too where it overrides the administrator's assignment for
-- that box (workspace_box_recipe_override) and Admin Settings allow it.
--
-- Additive - two nullable columns, new tables, and two unique indexes widened
-- to the scope - so the rollback floor stays.
ALTER TABLE box_recipe_catalog ADD COLUMN workspace_id BIGINT REFERENCES workspace (id) ON DELETE CASCADE;
ALTER TABLE box_recipe ADD COLUMN workspace_id BIGINT REFERENCES workspace (id) ON DELETE CASCADE;

DROP INDEX ux_box_recipe_catalog_name;
CREATE UNIQUE INDEX ux_box_recipe_catalog_name ON box_recipe_catalog (COALESCE(workspace_id, 0), lower(name));
DROP INDEX ux_box_recipe_key;
CREATE UNIQUE INDEX ux_box_recipe_key ON box_recipe (COALESCE(workspace_id, 0), lower(recipe_key));
CREATE INDEX ix_box_recipe_catalog_workspace ON box_recipe_catalog (workspace_id);

CREATE TABLE workspace_box_recipe_override (
    workspace_id BIGINT      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    box_ref      VARCHAR(40) NOT NULL,
    PRIMARY KEY (workspace_id, box_ref)
);

CREATE TABLE workspace_box_recipe_grant (
    workspace_id BIGINT      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    box_ref      VARCHAR(40) NOT NULL,
    catalog_id   BIGINT      NOT NULL REFERENCES box_recipe_catalog (id) ON DELETE CASCADE,
    PRIMARY KEY (workspace_id, box_ref, catalog_id)
);

CREATE TABLE workspace_box_recipe_mark (
    workspace_id BIGINT      NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    box_ref      VARCHAR(40) NOT NULL,
    recipe_id    BIGINT      NOT NULL REFERENCES box_recipe (id) ON DELETE CASCADE,
    mark         VARCHAR(10) NOT NULL,
    PRIMARY KEY (workspace_id, box_ref, recipe_id),
    CONSTRAINT ck_workspace_box_recipe_mark CHECK (mark IN ('ALWAYS', 'HIDE'))
);
