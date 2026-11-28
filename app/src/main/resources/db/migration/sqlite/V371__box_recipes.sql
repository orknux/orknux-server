-- Postgres V692: recipes, skills bound to boxes rather than agents, in
-- catalogs, and what each box grants and marks. Additive, so the rollback
-- floor stays.
CREATE TABLE box_recipe_catalog (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    name       VARCHAR(120) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    created_by VARCHAR(255) NOT NULL
);
CREATE UNIQUE INDEX ux_box_recipe_catalog_name ON box_recipe_catalog (lower(name));

CREATE TABLE box_recipe (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    catalog_id       BIGINT NOT NULL,
    name             VARCHAR(120) NOT NULL,
    recipe_key       VARCHAR(120) NOT NULL,
    description      VARCHAR(500),
    content          TEXT NOT NULL,
    enabled          BOOLEAN NOT NULL DEFAULT TRUE,
    last_modified_at TIMESTAMP NOT NULL,
    last_modified_by VARCHAR(255) NOT NULL,
    CONSTRAINT box_recipe_catalog_id_fkey FOREIGN KEY (catalog_id) REFERENCES box_recipe_catalog(id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX ux_box_recipe_key ON box_recipe (lower(recipe_key));

CREATE TABLE box_recipe_catalog_grant (
    box_ref    VARCHAR(40) NOT NULL,
    catalog_id BIGINT NOT NULL,
    PRIMARY KEY (box_ref, catalog_id),
    CONSTRAINT box_recipe_catalog_grant_catalog_id_fkey FOREIGN KEY (catalog_id) REFERENCES box_recipe_catalog(id) ON DELETE CASCADE
);

CREATE TABLE box_recipe_mark (
    box_ref   VARCHAR(40) NOT NULL,
    recipe_id BIGINT NOT NULL,
    mark      VARCHAR(10) NOT NULL,
    PRIMARY KEY (box_ref, recipe_id),
    CONSTRAINT ck_box_recipe_mark CHECK (mark IN ('ALWAYS', 'HIDE')),
    CONSTRAINT box_recipe_mark_recipe_id_fkey FOREIGN KEY (recipe_id) REFERENCES box_recipe(id) ON DELETE CASCADE
);
