-- A box session's push proxy: the nonce's hash and the connection it was opened
-- with. The postgres copy, V780, carries the reasoning.
ALTER TABLE tin_session ADD COLUMN git_nonce_hash varchar(64);
ALTER TABLE tin_session ADD COLUMN git_connection_id integer;
CREATE INDEX idx_tin_session_git_nonce_hash ON tin_session (git_nonce_hash);
