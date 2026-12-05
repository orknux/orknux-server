-- How often the clock re-reads one RSS source: null is the installation's
-- feed.fetch.minutes, 0 is never, any other number is minutes. As Postgres V708.
ALTER TABLE feed_source ADD COLUMN fetch_minutes INTEGER;
