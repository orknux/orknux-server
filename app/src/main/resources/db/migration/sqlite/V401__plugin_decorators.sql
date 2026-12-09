-- See the Postgres history's V722: a plugin's decorators.
ALTER TABLE plugin ADD COLUMN declared_decorators TEXT NOT NULL DEFAULT '[]';
