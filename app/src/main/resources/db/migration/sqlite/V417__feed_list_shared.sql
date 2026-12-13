-- See the Postgres V738: feed_list.shared, FALSE for every list there is, and
-- a shared list, Shared feeds, for each adder of a source that was the whole
-- workspace's before, holding every such source of theirs not already put
-- somewhere - so that what was seen by everybody still is. The column is
-- added in place; SQLite takes ADD COLUMN with a constant default.
ALTER TABLE feed_list ADD COLUMN shared BOOLEAN NOT NULL DEFAULT FALSE;

INSERT INTO feed_list (workspace_id, user_name, name, is_default, collapsed, shared)
    SELECT DISTINCT s.workspace_id, s.created_by, 'Shared feeds', FALSE, FALSE, TRUE
    FROM feed_source s
    WHERE s.shared = TRUE
      AND NOT EXISTS (SELECT 1 FROM feed_list_source p WHERE p.user_name = s.created_by AND p.source_id = s.id);

INSERT INTO feed_list_source (user_name, source_id, list_id)
    SELECT s.created_by, s.id, l.id
    FROM feed_source s
    JOIN feed_list l ON l.workspace_id = s.workspace_id AND l.user_name = s.created_by
                    AND l.name = 'Shared feeds' AND l.shared = TRUE AND l.is_default = FALSE
    WHERE s.shared = TRUE
      AND NOT EXISTS (SELECT 1 FROM feed_list_source p WHERE p.user_name = s.created_by AND p.source_id = s.id);
