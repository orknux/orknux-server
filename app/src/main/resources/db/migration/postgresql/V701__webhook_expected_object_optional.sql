-- A webhook trigger no longer has to name an expected object.
--
-- Without one it takes any JSON body and hands it on as it came. Requiring one
-- meant the Create Trigger button sat greyed out for somebody who had filled in
-- everything they could think of, because nobody had written down the shape
-- their sender posts yet. Where one is named it is still what a request is
-- checked against.
--
-- Additive: the CHECK only gets wider, so an older jar starts on it unchanged.
ALTER TABLE workflow_trigger DROP CONSTRAINT IF EXISTS ck_workflow_trigger_shape;
ALTER TABLE workflow_trigger ADD CONSTRAINT ck_workflow_trigger_shape CHECK (
    workflow_id IS NOT NULL OR (
        (type = 'INCOMING_CONNECTION' AND connection_id IS NOT NULL AND action IS NOT NULL) OR
        (type = 'SCHEDULED' AND cron IS NOT NULL) OR
        (type = 'WEBHOOK' AND webhook_path IS NOT NULL)
    )
);
