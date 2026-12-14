-- What a rule is for, in the administrator's words: shown on its folded line in Admin -> External Secrets.
ALTER TABLE file_secret_rule ADD COLUMN description VARCHAR(500);
