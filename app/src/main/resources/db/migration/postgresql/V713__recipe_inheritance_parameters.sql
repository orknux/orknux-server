-- Recipes extend one another and declare parameters. A recipe names the one it
-- extends by id (null: none), and keeps what it asks for and what it gives its
-- parents' parameters as JSON text - the recipe's own shape, read and written
-- whole with it. An agent's binding of a parameter may now be a value typed on
-- its settings rather than a workspace variable: literal_value, null for a
-- binding that names a variable as every binding did before.
-- Additive: three nullable columns and one, so the rollback floor stays. No
-- foreign key on extends_id: a parent with children is refused deletion in
-- code, in words naming them, which a constraint could only say as a failure.
ALTER TABLE box_recipe ADD COLUMN extends_id BIGINT;
ALTER TABLE box_recipe ADD COLUMN parameters TEXT;
ALTER TABLE box_recipe ADD COLUMN bindings TEXT;
ALTER TABLE agent_recipe_variable ADD COLUMN literal_value VARCHAR(2000);
