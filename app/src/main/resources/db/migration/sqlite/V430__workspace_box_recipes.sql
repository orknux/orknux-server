-- See the Postgres history's V751: recipes a workspace writes for itself, and
-- what each workspace shows of the recipes on each box.
ALTER TABLE box_recipe_catalog ADD COLUMN workspace_id INTEGER REFERENCES workspace (id) ON DELETE CASCADE;
ALTER TABLE box_recipe ADD COLUMN workspace_id INTEGER REFERENCES workspace (id) ON DELETE CASCADE;

DROP INDEX ux_box_recipe_catalog_name;
CREATE UNIQUE INDEX ux_box_recipe_catalog_name ON box_recipe_catalog (ifnull(workspace_id, 0), lower(name));
DROP INDEX ux_box_recipe_key;
CREATE UNIQUE INDEX ux_box_recipe_key ON box_recipe (ifnull(workspace_id, 0), lower(recipe_key));
CREATE INDEX ix_box_recipe_catalog_workspace ON box_recipe_catalog (workspace_id);

CREATE TABLE workspace_box_recipe_override (
    workspace_id INTEGER     NOT NULL,
    box_ref      VARCHAR(40) NOT NULL,
    PRIMARY KEY (workspace_id, box_ref),
    CONSTRAINT workspace_box_recipe_override_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE
);

CREATE TABLE workspace_box_recipe_grant (
    workspace_id INTEGER     NOT NULL,
    box_ref      VARCHAR(40) NOT NULL,
    catalog_id   INTEGER     NOT NULL,
    PRIMARY KEY (workspace_id, box_ref, catalog_id),
    CONSTRAINT workspace_box_recipe_grant_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE,
    CONSTRAINT workspace_box_recipe_grant_catalog_id_fkey FOREIGN KEY (catalog_id) REFERENCES box_recipe_catalog(id) ON DELETE CASCADE
);

CREATE TABLE workspace_box_recipe_mark (
    workspace_id INTEGER     NOT NULL,
    box_ref      VARCHAR(40) NOT NULL,
    recipe_id    INTEGER     NOT NULL,
    mark         VARCHAR(10) NOT NULL,
    PRIMARY KEY (workspace_id, box_ref, recipe_id),
    CONSTRAINT ck_workspace_box_recipe_mark CHECK (mark IN ('ALWAYS', 'HIDE')),
    CONSTRAINT workspace_box_recipe_mark_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES workspace(id) ON DELETE CASCADE,
    CONSTRAINT workspace_box_recipe_mark_recipe_id_fkey FOREIGN KEY (recipe_id) REFERENCES box_recipe(id) ON DELETE CASCADE
);
