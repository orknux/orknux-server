-- SQLite twin of Postgres V743: each person's pinned pages, the chips at the
-- left end of the footer. See the Postgres file for what each column holds.
CREATE TABLE page_pin (
    id         INTEGER PRIMARY KEY,
    user_name  VARCHAR(255)  NOT NULL,
    address    VARCHAR(2000) NOT NULL,
    title      VARCHAR(120)  NOT NULL,
    position   INTEGER       NOT NULL DEFAULT 0,
    created_at TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_page_pin_owner ON page_pin (user_name, position);
