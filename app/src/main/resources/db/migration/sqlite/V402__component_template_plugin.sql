-- A template a plugin brings: kept with the plugin that declared it, replaced
-- when the plugin is, and gone with it. Null for a template an administrator
-- published, which is every template there was before.
ALTER TABLE component_template ADD COLUMN plugin_id INTEGER REFERENCES plugin (id) ON DELETE CASCADE;
CREATE INDEX component_template_plugin_idx ON component_template (plugin_id);
