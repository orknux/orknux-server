-- Podcast episodes on feed items, and where each person stopped listening.
--
-- An RSS or Atom item that carries an audio enclosure is an episode: media_url
-- is the audio's own address, played by the reader's browser straight from the
-- publisher, media_type what the enclosure says it is (audio/mpeg), and
-- media_bytes the length it declares. duration_seconds, episode, season and
-- explicit_content are what the item's iTunes tags say (itunes:duration,
-- itunes:episode, itunes:season, itunes:explicit); null where it says nothing.
-- Whether a source is a podcast is not stored: it is read off its items, so a
-- feed that starts or stops carrying episodes is told apart on its next read.
--
-- feed_item_state.position_seconds is where one person stopped in an episode,
-- so the player resumes there on any device; null where they never played it
-- or played it to the end, which marks it read instead.
--
-- Additive: nullable columns only; the rollback floor stays.
ALTER TABLE feed_item ADD COLUMN media_url VARCHAR(2000);
ALTER TABLE feed_item ADD COLUMN media_type VARCHAR(100);
ALTER TABLE feed_item ADD COLUMN media_bytes BIGINT;
ALTER TABLE feed_item ADD COLUMN duration_seconds INTEGER;
ALTER TABLE feed_item ADD COLUMN episode INTEGER;
ALTER TABLE feed_item ADD COLUMN season INTEGER;
ALTER TABLE feed_item ADD COLUMN explicit_content BOOLEAN;

ALTER TABLE feed_item_state ADD COLUMN position_seconds INTEGER;
