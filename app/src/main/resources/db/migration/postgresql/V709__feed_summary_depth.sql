-- How long a feed summary is: GIST (one or two sentences), BRIEF (a short
-- paragraph or three bullets) or DETAILED, chosen beside the model picker in the reading
-- pane. A summary is kept per entry, answerer, language and depth, so changing
-- the depth shows the one kept for it. Every summary written before is the
-- long one, DETAILED.
--
-- Additive: a column with a default, and the uniqueness widened by it.
ALTER TABLE feed_item_summary ADD COLUMN depth VARCHAR(16) NOT NULL DEFAULT 'DETAILED';
ALTER TABLE feed_item_summary DROP CONSTRAINT uq_feed_item_summary;
ALTER TABLE feed_item_summary ADD CONSTRAINT uq_feed_item_summary UNIQUE (item_id, answered_by, language, depth);
