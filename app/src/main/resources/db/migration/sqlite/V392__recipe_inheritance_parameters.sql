-- Recipes extend one another and declare parameters; an agent's binding may be
-- a typed value. The postgres copy, V713, carries the reasoning.
ALTER TABLE box_recipe ADD COLUMN extends_id INTEGER;
ALTER TABLE box_recipe ADD COLUMN parameters TEXT;
ALTER TABLE box_recipe ADD COLUMN bindings TEXT;
ALTER TABLE agent_recipe_variable ADD COLUMN literal_value VARCHAR(2000);
