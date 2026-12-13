-- See the Postgres V737: an item's podcast episode - its audio's address,
-- type and length, and its iTunes duration, episode, season and explicit mark
-- - and where each person stopped in it. Columns added in place, all nullable,
-- so neither table is built again.
ALTER TABLE feed_item ADD COLUMN media_url VARCHAR(2000);
ALTER TABLE feed_item ADD COLUMN media_type VARCHAR(100);
ALTER TABLE feed_item ADD COLUMN media_bytes BIGINT;
ALTER TABLE feed_item ADD COLUMN duration_seconds INTEGER;
ALTER TABLE feed_item ADD COLUMN episode INTEGER;
ALTER TABLE feed_item ADD COLUMN season INTEGER;
ALTER TABLE feed_item ADD COLUMN explicit_content BOOLEAN;

ALTER TABLE feed_item_state ADD COLUMN position_seconds INTEGER;
