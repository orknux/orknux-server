-- The watchers skill goes back to Offer on every agent that has it at Always.
--
-- V338 made it Always so an agent would read it before reaching for a
-- wake-up; that made every conversation, a "hi" included, start with a
-- skill_load. The briefing's How you run now says in a few lines what a
-- watcher is and points at the skill for the rest, which is what Always was
-- for, without the call.
--
-- The Always list is ordered by position and keyed on (agent_id, position),
-- and a gap left in it reads back as a null entry, so the rows after watchers
-- move down one: first out of the way above 100000, so no two rows share a
-- position at any moment on either engine, then back down. Only an agent that
-- has watchers at Always is touched.
UPDATE agent_required_skill SET position = position + 100000
WHERE EXISTS (
    SELECT 1 FROM agent_required_skill w
    WHERE w.agent_id = agent_required_skill.agent_id AND w.name = 'watchers' AND w.position < agent_required_skill.position
);
DELETE FROM agent_required_skill WHERE name = 'watchers';
UPDATE agent_required_skill SET position = position - 100001 WHERE position >= 100000;
