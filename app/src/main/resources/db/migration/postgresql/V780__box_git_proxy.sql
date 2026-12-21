-- A box session can push to a git host through this server, which adds the
-- credential of a connection its agent holds on the way out - the token never
-- enters the box. The session is given a random nonce that names it in the
-- proxy's address; what is kept here is the nonce's SHA-256, so a read of this
-- table opens nothing, and the connection it was opened with.
--
-- Additive - two nullable columns - so rollback-floor stays where it is.
ALTER TABLE tin_session ADD COLUMN git_nonce_hash VARCHAR(64);
ALTER TABLE tin_session ADD COLUMN git_connection_id BIGINT;
CREATE INDEX idx_tin_session_git_nonce_hash ON tin_session (git_nonce_hash);
