-- An agent's own mark on a box's recipe, over the box's: Offer, Always or Hide.
-- Only the exceptions are rows, as an agent's skill marks are; a recipe with
-- none follows the box. By box ref and recipe id, as box_recipe_mark is.
-- Additive: a new table an older jar does not know, so the rollback floor stays.

CREATE TABLE agent_recipe_mark (
    agent_id  BIGINT      NOT NULL REFERENCES agent (id) ON DELETE CASCADE,
    position  INTEGER     NOT NULL,
    box_ref   VARCHAR(40) NOT NULL,
    recipe_id BIGINT      NOT NULL,
    mark      VARCHAR(10) NOT NULL,
    PRIMARY KEY (agent_id, position),
    CONSTRAINT ck_agent_recipe_mark CHECK (mark IN ('ALWAYS', 'OFFER', 'HIDE'))
);
