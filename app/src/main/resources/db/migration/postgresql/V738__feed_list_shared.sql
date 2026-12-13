-- A feed list may be shared with the workspace, and a source is seen by the
-- workspace exactly when it sits in a shared list: feed_list.shared.
--
-- Visibility lives on the list. A source sits in its adder's list - the one
-- they put it in (feed_list_source), else their default list - and is visible
-- to everybody who sees the workspace when that list is shared, and to its
-- adder alone when it is not. feed_source.shared stays, as that answer kept
-- with the source, so every reader of a source asks one column: the server
-- writes it whenever a source moves between its adder's lists, a list is
-- shared or made private, or a list is removed.
--
-- Every source there was before was the whole workspace's (V736 kept them
-- shared). So that none of them stops being seen, each adder of one gets a
-- shared list, Shared feeds, holding every such source of theirs they have
-- not already put somewhere; they can rename it, move sources out of it, or
-- make it private, which is then their decision rather than the upgrade's.
--
-- Additive: a column with a default, FALSE for every list there is, and rows
-- written; the rollback floor stays.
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
