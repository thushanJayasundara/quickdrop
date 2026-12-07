-- +goose Up

-- Where couriers collect orders: dark stores (grocery) and, later, restaurants.
-- courier-service keeps its own copy of these locations (database per service).
CREATE TABLE pickups (
    id   UUID PRIMARY KEY,
    name TEXT             NOT NULL,
    kind TEXT             NOT NULL CHECK (kind IN ('DARK_STORE', 'RESTAURANT')),
    lat  DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng  DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180)
);

-- One row per courier; id = the courier's Keycloak user id (JWT "sub").
-- version is for optimistic locking: a claim says "WHERE version = what I read" and bumps it,
-- so two orders can never both take the same courier.
CREATE TABLE couriers (
    id            UUID PRIMARY KEY,
    name          TEXT        NOT NULL,
    vehicle       TEXT        NOT NULL CHECK (vehicle IN ('BIKE', 'SCOOTER', 'CAR')),
    status        TEXT        NOT NULL CHECK (status IN ('OFFLINE', 'AVAILABLE', 'BUSY')),
    assignment_id UUID,
    version       INT         NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL,
    CHECK ((status = 'BUSY') = (assignment_id IS NOT NULL)) -- busy exactly when on a delivery
);

-- One delivery: one order, at most one courier. The live position is NOT here (it is in Redis).
CREATE TABLE assignments (
    id              UUID PRIMARY KEY,
    order_id        UUID        NOT NULL UNIQUE, -- one assignment per order: a repeated event finds the first
    order_type      TEXT        NOT NULL CHECK (order_type IN ('GROCERY', 'RESTAURANT')),
    pickup_id       UUID        NOT NULL REFERENCES pickups (id),
    pickup_lat      DOUBLE PRECISION NOT NULL, -- copied: the search must not depend on a later edit
    pickup_lng      DOUBLE PRECISION NOT NULL,
    status          TEXT        NOT NULL
                    CHECK (status IN ('WAITING', 'ASSIGNED', 'AT_PICKUP', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    courier_id      UUID REFERENCES couriers (id),
    distance_meters INT         NOT NULL DEFAULT 0,
    eta_seconds     INT         NOT NULL DEFAULT 0,
    attempts        INT         NOT NULL DEFAULT 0,
    cancel_reason   TEXT,
    version         INT         NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL,
    assigned_at     TIMESTAMPTZ,
    updated_at      TIMESTAMPTZ NOT NULL
);

-- The retry job reads waiting orders, oldest first.
CREATE INDEX idx_assignments_waiting ON assignments (created_at) WHERE status = 'WAITING';

-- Safety net in the database itself: a courier can have only ONE active delivery,
-- even if a bug in the code tried to give them two.
CREATE UNIQUE INDEX uq_assignments_one_active_per_courier ON assignments (courier_id)
    WHERE status IN ('ASSIGNED', 'AT_PICKUP', 'PICKED_UP');

-- Transactional outbox: events are saved in the same transaction as the change.
-- seq gives the publish order (events of one transaction share created_at).
CREATE TABLE outbox (
    id             UUID PRIMARY KEY,
    seq            BIGSERIAL,
    aggregate_type TEXT        NOT NULL,
    aggregate_id   TEXT        NOT NULL, -- also the Kafka key (order id)
    event_type     TEXT        NOT NULL,
    payload        JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL,
    published_at   TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox (seq) WHERE published_at IS NULL;

-- Idempotent consumer (K3): Kafka delivers at least once, so every handled eventId is recorded.
CREATE TABLE processed_events (
    event_id     UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- +goose Down
DROP TABLE processed_events;
DROP TABLE outbox;
DROP TABLE assignments;
DROP TABLE couriers;
DROP TABLE pickups;
