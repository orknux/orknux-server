-- Each workspace's Reddit app becomes a connection of type REDDIT (V717; SQLite V396) named
-- "Reddit" - "Reddit app" where the workspace already has a connection of that
-- name - and its Reddit feed sources point at it.
--
-- The secret is copied as it is stored: workspace_reddit.client_secret and
-- workspace_connection.secret go through the same SecretConverter, whose
-- envelope binds nothing to the column it sits in, so the ciphertext opens the
-- same in either - and a value still in plaintext is the secret sweep's either
-- way. A reference to a workspace variable is copied as the reference.
--
-- Written so that running it again changes nothing: a workspace that already
-- has a Reddit connection is passed over, and a source that names one is left
-- alone. FeedRedditSourceTest runs it again on rows of its own. The same text
-- is the Postgres V718, word for word.

INSERT INTO workspace_connection (workspace_id, name, type, url, auth_type, secret, secret_variable_id, client_id)
SELECT r.workspace_id,
       CASE
           WHEN EXISTS (SELECT 1 FROM workspace_connection c WHERE c.workspace_id = r.workspace_id AND c.name = 'Reddit')
               THEN 'Reddit app'
           ELSE 'Reddit'
       END,
       'REDDIT',
       'https://oauth.reddit.com',
       'NONE',
       r.client_secret,
       r.client_secret_variable_id,
       r.client_id
FROM workspace_reddit r
WHERE (r.client_id IS NOT NULL OR r.client_secret IS NOT NULL OR r.client_secret_variable_id IS NOT NULL)
  AND NOT EXISTS (SELECT 1 FROM workspace_connection c WHERE c.workspace_id = r.workspace_id AND c.type = 'REDDIT');

UPDATE feed_source
SET connection_id = (SELECT min(c.id)
                     FROM workspace_connection c
                     WHERE c.workspace_id = feed_source.workspace_id
                       AND c.type = 'REDDIT')
WHERE kind = 'REDDIT'
  AND connection_id IS NULL;
