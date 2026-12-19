-- See the Postgres history's V749: a plugin's pages.
ALTER TABLE plugin ADD COLUMN declared_pages TEXT NOT NULL DEFAULT '[]';
