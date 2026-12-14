-- A rule is for mounted files or for named environment variables, never both: each list matches its own kind of name.
ALTER TABLE file_secret_rule ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'FILES' CONSTRAINT ck_file_secret_rule_source CHECK (source IN ('FILES', 'ENVIRONMENT'));
