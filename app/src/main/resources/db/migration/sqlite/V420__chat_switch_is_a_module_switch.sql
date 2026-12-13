-- SQLite twin of Postgres V741. The chat switch becomes the Chat perspective's switch in Admin -> Settings -> Modules.
-- One switch, not two: the value an administrator set is carried to the new name,
-- and the old row goes. An untouched installation has neither row, and chat stays on.
INSERT INTO installation_setting (name, value, last_modified_at, last_modified_by)
SELECT 'modules.chat.enabled', value, last_modified_at, last_modified_by
FROM installation_setting
WHERE name = 'chat.enabled'
  AND NOT EXISTS (SELECT 1 FROM installation_setting WHERE name = 'modules.chat.enabled');

DELETE FROM installation_setting WHERE name = 'chat.enabled';
