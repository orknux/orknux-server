-- How often the clock re-reads one RSS source, chosen on its Edit dialog: null
-- is the installation's feed.fetch.minutes, 0 is never (only Refresh), and any
-- other number is minutes. The choices are the API's FeedUpdateEvery, so the
-- column holds only what that enum maps to.
--
-- Additive: one nullable column.
ALTER TABLE feed_source ADD COLUMN fetch_minutes INTEGER;
