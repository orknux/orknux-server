-- Where a model's prices came from, when Orknux filled them in rather than
-- somebody typing them.
--
-- prices_from     the price list the filled prices were read from, as the
--                 page says it: "Anthropic list 2026-12-19". Null where no
--                 price on the model is the list's.
-- prices_filled   which fields the list (or the provider's own model listing)
--                 filled, comma-separated: input,cachedInput,cacheWrite,output,
--                 contextWindow,maxOutput. A field somebody edits leaves it, so
--                 a later list never writes over what a person typed.
-- prices_checked  the version of the price list last applied to the model, so
--                 the start-up and sweep backfill visits each model at most once
--                 per version.
--
-- Additive and nullable: an older jar ignores all three.
ALTER TABLE llm_model ADD COLUMN prices_from VARCHAR(120);
ALTER TABLE llm_model ADD COLUMN prices_filled VARCHAR(120);
ALTER TABLE llm_model ADD COLUMN prices_checked VARCHAR(80);
