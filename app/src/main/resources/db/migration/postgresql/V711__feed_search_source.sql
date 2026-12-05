-- A feed source that is a web search: the workspace's own search engine runs
-- search_query on the source's schedule, and each result becomes an item.
-- search_news asks for recent news only (Tavily's news topic, Brave's news
-- index, over the past week).
--
-- Additive: two columns, one with a default, and both CHECKs widened by the
-- new kind - a SEARCH source has a query, as an RSS one has an address.
ALTER TABLE feed_source ADD COLUMN search_query VARCHAR(500);
ALTER TABLE feed_source ADD COLUMN search_news BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_kind;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_kind CHECK (kind IN ('RSS', 'WORKFLOW', 'SEARCH'));

ALTER TABLE feed_source DROP CONSTRAINT ck_feed_source_shape;
ALTER TABLE feed_source ADD CONSTRAINT ck_feed_source_shape CHECK (
    (kind = 'RSS' AND url IS NOT NULL)
    OR (kind = 'WORKFLOW' AND workflow_id IS NOT NULL)
    OR (kind = 'SEARCH' AND search_query IS NOT NULL)
);
