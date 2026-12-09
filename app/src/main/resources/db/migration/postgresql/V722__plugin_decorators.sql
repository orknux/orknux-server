-- What a plugin changes about how the server presents something: its decorators,
-- each a name and the target it decorates. None on every plugin already loaded,
-- until it is loaded again.
ALTER TABLE plugin ADD COLUMN declared_decorators TEXT NOT NULL DEFAULT '[]';
