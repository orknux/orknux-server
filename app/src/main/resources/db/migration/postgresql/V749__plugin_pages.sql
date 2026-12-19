-- The pages a plugin adds to the interface: each a name, a title, the line under
-- it and the top section (or Admin) it is listed under. None on every plugin
-- already loaded, until it is loaded again.
ALTER TABLE plugin ADD COLUMN declared_pages TEXT NOT NULL DEFAULT '[]';
