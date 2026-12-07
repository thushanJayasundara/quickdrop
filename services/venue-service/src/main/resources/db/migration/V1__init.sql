-- venue_db: restaurants, their menus, and who works where.
-- Foreign keys only inside this database (golden rule 2: other services' ids are plain columns).

CREATE TABLE venues (
    id           UUID PRIMARY KEY,
    name         TEXT             NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    cuisine      TEXT             NOT NULL,
    address      TEXT             NOT NULL,
    lat          DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng          DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
    is_open      BOOLEAN          NOT NULL,
    prep_minutes INT              NOT NULL CHECK (prep_minutes BETWEEN 1 AND 120),
    version      INT              NOT NULL DEFAULT 0, -- optimistic locking
    updated_at   TIMESTAMPTZ      NOT NULL DEFAULT now()
);

CREATE TABLE menu_items (
    id          UUID PRIMARY KEY,
    venue_id    UUID        NOT NULL REFERENCES venues (id),
    name        TEXT        NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    description TEXT        NOT NULL DEFAULT '',
    category    TEXT        NOT NULL,
    price_cents BIGINT      NOT NULL CHECK (price_cents BETWEEN 1 AND 100000), -- money in cents
    available   BOOLEAN     NOT NULL,
    version     INT         NOT NULL DEFAULT 0,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX menu_items_by_venue ON menu_items (venue_id);

-- Staff: Keycloak user ids (the token's sub) allowed to run a restaurant's kitchen.
CREATE TABLE venue_staff (
    venue_id UUID        NOT NULL REFERENCES venues (id),
    user_id  TEXT        NOT NULL,
    added_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (venue_id, user_id)
);
CREATE INDEX venue_staff_by_user ON venue_staff (user_id);

-- Invites: an email waiting to become a staff link when its verified owner logs in.
CREATE TABLE venue_invites (
    venue_id   UUID        NOT NULL REFERENCES venues (id),
    email      TEXT        NOT NULL CHECK (email = lower(email)),
    invited_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (venue_id, email)
);
CREATE INDEX venue_invites_by_email ON venue_invites (email);
