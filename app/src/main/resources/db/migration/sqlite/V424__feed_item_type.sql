-- SQLite twin of Postgres V745.
-- What a feed entry is to look at - NEWS, AUDIO, VIDEO or IMAGE - for the
-- Feeds list's type filter and the icon on each row. FeedItemTypes decides it
-- whenever an entry is written; this fills it for the entries already held,
-- as far as SQL can say.
--
-- Kept on the row rather than worked out in the query, because two of the
-- rules are not SQL: a picture with a caption is a picture and little *text*,
-- which is the HTML's text rather than its length, and a Lemmy picture post is
-- told by the picture its content opens with. The rows those rules decide -
-- the ones whose content carries a picture - are left NULL here, and
-- FeedItemTypeSweep types them at start; until it has, NULL reads as NEWS.
--
-- Additive: a nullable column and an index; the rollback floor stays.
ALTER TABLE feed_item ADD COLUMN item_type VARCHAR(8);

UPDATE feed_item SET item_type = CASE
    WHEN media_url IS NOT NULL AND media_type LIKE 'video/%' THEN 'VIDEO'
    WHEN media_url IS NOT NULL THEN 'AUDIO'
    WHEN source_id IN (SELECT id FROM feed_source WHERE kind = 'PEERTUBE') THEN 'VIDEO'
    WHEN source_id IN (SELECT id FROM feed_source WHERE kind = 'PIXELFED') THEN 'IMAGE'
    WHEN content IS NULL OR LOWER(content) NOT LIKE '%<img%' THEN 'NEWS'
END;

CREATE INDEX idx_feed_item_type ON feed_item (source_id, item_type);
