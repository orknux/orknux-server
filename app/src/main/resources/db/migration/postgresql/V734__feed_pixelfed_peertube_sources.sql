-- Pixelfed and PeerTube as feed sources, read through each server's public API
-- without signing in.
--
-- A PIXELFED source reads what a MASTODON one does, from the same columns:
-- the server in fediverse_instance, a hashtag or an account in fediverse_target,
-- and which of the two in mastodon_timeline (TAG or ACCOUNT - Pixelfed's API is
-- Mastodon's, and its timelines are kept to signed-in accounts, so the two
-- timelines are never stored on one).
--
-- A PEERTUBE source has the server and, but for the server's own and trending
-- videos, a channel, an account or a tag in fediverse_target; what it lists is
-- the new peertube_listing: CHANNEL, ACCOUNT, TAG, LOCAL or TRENDING. A video's
-- likes and comment count go in feed_item's points and comment_count, as a
-- post's do.
--
-- Additive: one nullable column and both feed_source CHECKs widened by the new
-- kinds; the rollback floor stays.
ALTER TABLE feed_source ADD COLUMN peertube_listing VARCHAR(16);

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_kind;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH', 'REDDIT', 'MASTODON', 'LEMMY', 'PIXELFED', 'PEERTUBE'));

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
);
