-- Notifications an agent sends a person, and the devices they reach.
--
-- An agent told "remind me in two hours" had nowhere to put it but its own
-- conversation, which nobody was looking at. notify_person writes to the bell
-- the tracker already rings - and so to mail, for whoever chose it - and to
-- every device the person switched on for push: a phone's browser, a desktop's.

-- What to open when the news is pressed: the chat or the session it came from.
ALTER TABLE issue_news ADD COLUMN link VARCHAR(500);

-- One browser that may be pushed to, as the browser's push service handed it
-- over: where to post, and the two keys the message is encrypted for. Pushing
-- to an endpoint that answers gone removes it.
CREATE TABLE push_subscription (
    id           BIGSERIAL PRIMARY KEY,
    user_name    VARCHAR(120)  NOT NULL,
    endpoint     VARCHAR(1000) NOT NULL,
    p256dh       VARCHAR(200)  NOT NULL,
    auth         VARCHAR(100)  NOT NULL,
    label        VARCHAR(200),
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
    last_sent_at TIMESTAMPTZ,
    CONSTRAINT uq_push_subscription_endpoint UNIQUE (endpoint)
);
CREATE INDEX push_subscription_user_idx ON push_subscription (user_name);

-- A notification asked for later - "in two hours" - held until it is due, and
-- then written to the bell like one sent at once.
CREATE TABLE person_notification (
    id           BIGSERIAL PRIMARY KEY,
    workspace_id BIGINT       NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    user_name    VARCHAR(120) NOT NULL,
    agent_name   VARCHAR(120) NOT NULL,
    body         TEXT         NOT NULL,
    link         VARCHAR(500),
    session_id   BIGINT,
    due_at       TIMESTAMPTZ  NOT NULL,
    sent_at      TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX person_notification_due_idx ON person_notification (sent_at, due_at);
CREATE INDEX person_notification_workspace_idx ON person_notification (workspace_id);
