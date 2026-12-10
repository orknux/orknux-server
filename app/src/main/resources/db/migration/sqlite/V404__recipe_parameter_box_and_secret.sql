-- A recipe parameter an agent gives on one box only, over what it gives on every box (box_ref null).
ALTER TABLE agent_recipe_variable ADD COLUMN box_ref VARCHAR(40);

-- The secrets a recipe gives its own secret parameters, typed in place: a JSON
-- object of name to value, encrypted whole like every credential, and never
-- sent back to a browser or carried in an export.
ALTER TABLE box_recipe ADD COLUMN parameter_secrets TEXT;
