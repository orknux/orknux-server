-- PieFed as a feed source, read through each server's public API - Lemmy's,
-- under /api/alpha - without signing in.
--
-- A PIEFED source reads what a LEMMY one does, from the same columns: the
-- server in fediverse_instance, a community as name or name@server in
-- fediverse_target, and the order in lemmy_sort.
--
-- Additive: both feed_source CHECKs widened by the new kind; the rollback floor stays.
ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_kind;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH', 'REDDIT', 'MASTODON', 'LEMMY', 'PIXELFED', 'PEERTUBE', 'PIEFED'));

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_shape;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_shape CHECK (
    (kind = 'RSS' AND url IS NOT NULL)
    OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
    OR (kind = 'SEARCH' AND search_query IS NOT NULL)
    OR (kind = 'REDDIT' AND (reddit_target IS NOT NULL OR reddit_query IS NOT NULL))
    OR (kind = 'MASTODON' AND fediverse_instance IS NOT NULL AND mastodon_timeline IS NOT NULL)
    OR (kind = 'LEMMY' AND fediverse_instance IS NOT NULL AND fediverse_target IS NOT NULL)
    OR (kind = 'PIXELFED' AND fediverse_instance IS NOT NULL AND fediverse_target IS NOT NULL AND mastodon_timeline IS NOT NULL)
    OR (kind = 'PEERTUBE' AND fediverse_instance IS NOT NULL AND peertube_listing IS NOT NULL)
    OR (kind = 'PIEFED' AND fediverse_instance IS NOT NULL AND fediverse_target IS NOT NULL)
);
