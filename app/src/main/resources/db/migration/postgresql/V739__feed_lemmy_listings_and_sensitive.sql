-- Lemmy and PieFed sources read more than one community, and may ask for the
-- posts their server marks NSFW.
--
-- feed_source.lemmy_reads says what on the server a LEMMY or PIEFED source
-- reads: COMMUNITY (the community in fediverse_target, as every source did
-- before, and what null means), LOCAL or ALL (the server's own posts, or
-- everything it knows of - no target), and on PieFed POPULAR (no target),
-- FEED or TOPIC (a feed's or topic's name in fediverse_target). lemmy_sort
-- takes more orders; it holds the enum's name and was never checked.
--
-- feed_source.fediverse_sensitive asks the server for posts marked NSFW as
-- well, which are left out otherwise; feed_item.sensitive keeps that mark on
-- each post so the reading pane hides its pictures until asked.
--
-- Additive: nullable or defaulted columns and ck_feed_source_shape widened -
-- a LEMMY or PIEFED source may now leave fediverse_target empty where
-- lemmy_reads names a listing that takes none; the rollback floor stays.
ALTER TABLE feed_source ADD COLUMN lemmy_reads VARCHAR(16);
ALTER TABLE feed_source ADD COLUMN fediverse_sensitive BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE feed_item ADD COLUMN sensitive BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_shape;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_shape CHECK (
    (kind = 'RSS' AND url IS NOT NULL)
    OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
    OR (kind = 'SEARCH' AND search_query IS NOT NULL)
    OR (kind = 'REDDIT' AND (reddit_target IS NOT NULL OR reddit_query IS NOT NULL))
    OR (kind = 'MASTODON' AND fediverse_instance IS NOT NULL AND mastodon_timeline IS NOT NULL)
    OR (kind = 'LEMMY' AND fediverse_instance IS NOT NULL AND (fediverse_target IS NOT NULL OR lemmy_reads IN ('LOCAL', 'ALL')))
    OR (kind = 'PIXELFED' AND fediverse_instance IS NOT NULL AND fediverse_target IS NOT NULL AND mastodon_timeline IS NOT NULL)
    OR (kind = 'PEERTUBE' AND fediverse_instance IS NOT NULL AND peertube_listing IS NOT NULL)
    OR (kind = 'PIEFED' AND fediverse_instance IS NOT NULL AND (fediverse_target IS NOT NULL OR lemmy_reads IN ('LOCAL', 'ALL', 'POPULAR')))
);
