-- Postgres V710. A recipe installed from orknux.ai remembers where it came from: the slug
-- orknux.ai keeps for ever, the version copied, and a digest of what that
-- version wrote, so an update can say it would overwrite local edits. Null on
-- every recipe written here. Additive - three nullable columns and an index -
-- so the rollback floor stays.
ALTER TABLE box_recipe ADD COLUMN market_slug VARCHAR(120);
ALTER TABLE box_recipe ADD COLUMN market_version INTEGER;
ALTER TABLE box_recipe ADD COLUMN market_digest VARCHAR(64);
-- One copy per orknux.ai recipe; NULLs are distinct on both engines, so local recipes are untouched.
CREATE UNIQUE INDEX ux_box_recipe_market_slug ON box_recipe (market_slug);
