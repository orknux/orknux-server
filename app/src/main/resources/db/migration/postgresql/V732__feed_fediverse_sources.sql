-- Mastodon and Lemmy as feed sources, read through each server's public API
-- without signing in; Reddit is no longer one.
--
-- feed_source gains what the two new kinds read: the server (fediverse_instance,
-- its base address - https://mastodon.social), what on it (fediverse_target: a
-- hashtag or an account on a MASTODON source, a community on a LEMMY one), and
-- how (mastodon_timeline: TAG, ACCOUNT, LOCAL or PUBLIC; lemmy_sort: HOT, NEW or
-- TOP_DAY). A post's score and comment count go in feed_item's points and
-- comment_count, and its page in discussion_url, as a Reddit post's did.
--
-- REDDIT stays allowed by both CHECKs: an installation's Reddit sources are
-- kept, with what they read, and shown as no longer read - nothing is deleted,
-- and the reddit_* and connection_id columns stay for an older jar rolled back
-- to, which still reads them.
--
-- Additive: nullable columns and both feed_source CHECKs widened by the new
-- kinds; the rollback floor stays.
ALTER TABLE feed_source ADD COLUMN fediverse_instance VARCHAR(300);
ALTER TABLE feed_source ADD COLUMN fediverse_target VARCHAR(300);
ALTER TABLE feed_source ADD COLUMN mastodon_timeline VARCHAR(16);
ALTER TABLE feed_source ADD COLUMN lemmy_sort VARCHAR(16);

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_kind;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH', 'REDDIT', 'MASTODON', 'LEMMY'));

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_shape;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_shape CHECK (
    (kind = 'RSS' AND url IS NOT NULL)
    OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
    OR (kind = 'SEARCH' AND search_query IS NOT NULL)
    OR (kind = 'REDDIT' AND (reddit_target IS NOT NULL OR reddit_query IS NOT NULL))
    OR (kind = 'MASTODON' AND fediverse_instance IS NOT NULL AND mastodon_timeline IS NOT NULL)
    OR (kind = 'LEMMY' AND fediverse_instance IS NOT NULL AND fediverse_target IS NOT NULL)
);
