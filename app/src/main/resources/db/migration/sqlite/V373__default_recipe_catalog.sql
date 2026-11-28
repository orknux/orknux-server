-- Postgres V694. One recipe catalog that is always there, as a workspace's General memory
-- catalog is (V276): without it the Recipes page opens on "No catalogs yet" and
-- the first recipe waits on a piece of setup. It can be renamed and not
-- deleted, which is why it is a flag and not a name. Every box is given it,
-- the local one too, so a recipe written there reaches every box's agents at
-- Offer with nothing else done; a box can still be taken from it.
-- Additive, so the rollback floor stays.
ALTER TABLE box_recipe_catalog ADD COLUMN is_default BOOLEAN NOT NULL DEFAULT FALSE;

INSERT INTO box_recipe_catalog (name, created_at, created_by, is_default)
SELECT 'General', CURRENT_TIMESTAMP, 'system', true
WHERE NOT EXISTS (SELECT 1 FROM box_recipe_catalog WHERE lower(name) = 'general');

UPDATE box_recipe_catalog SET is_default = TRUE WHERE lower(name) = 'general';

INSERT INTO box_recipe_catalog_grant (box_ref, catalog_id)
SELECT b.ref, c.id
FROM (SELECT CAST(id AS varchar(40)) AS ref FROM tin UNION SELECT 'local') b
CROSS JOIN box_recipe_catalog c
WHERE c.is_default
  AND NOT EXISTS (SELECT 1 FROM box_recipe_catalog_grant g WHERE g.box_ref = b.ref AND g.catalog_id = c.id);
