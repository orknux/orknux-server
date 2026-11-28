-- Recipes: skills bound to boxes rather than agents. Installation-wide, as
-- boxes are, kept in catalogs; a box grants catalogs and marks a recipe in
-- them Always or Hide, every other one being Offer. A box is named by its id,
-- or `local` for the local box, which has no row.
--
-- Additive - new tables only - so the rollback floor stays.
CREATE TABLE box_recipe_catalog (
    id         BIGSERIAL PRIMARY KEY,
    name       VARCHAR(120) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by VARCHAR(255) NOT NULL
);
CREATE UNIQUE INDEX ux_box_recipe_catalog_name ON box_recipe_catalog (lower(name));

CREATE TABLE box_recipe (
    id               BIGSERIAL PRIMARY KEY,
    catalog_id       BIGINT NOT NULL REFERENCES box_recipe_catalog (id) ON DELETE CASCADE,
    name             VARCHAR(120) NOT NULL,
    recipe_key       VARCHAR(120) NOT NULL,
    description      VARCHAR(500),
    content          TEXT NOT NULL,
    enabled          BOOLEAN NOT NULL DEFAULT TRUE,
    last_modified_at TIMESTAMPTZ NOT NULL,
    last_modified_by VARCHAR(255) NOT NULL
);
CREATE UNIQUE INDEX ux_box_recipe_key ON box_recipe (lower(recipe_key));

CREATE TABLE box_recipe_catalog_grant (
    box_ref    VARCHAR(40) NOT NULL,
    catalog_id BIGINT NOT NULL REFERENCES box_recipe_catalog (id) ON DELETE CASCADE,
    PRIMARY KEY (box_ref, catalog_id)
);

CREATE TABLE box_recipe_mark (
    box_ref   VARCHAR(40) NOT NULL,
    recipe_id BIGINT NOT NULL REFERENCES box_recipe (id) ON DELETE CASCADE,
    mark      VARCHAR(10) NOT NULL,
    PRIMARY KEY (box_ref, recipe_id),
    CONSTRAINT ck_box_recipe_mark CHECK (mark IN ('ALWAYS', 'HIDE'))
);
