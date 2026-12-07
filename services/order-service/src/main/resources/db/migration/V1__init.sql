-- order_db: restaurant orders. venue_id and customer_id are plain columns (golden rule 2: other
-- services' ids are never foreign keys). Names, prices and the restaurant's location are COPIED
-- at checkout (*_snapshot), so a later menu change never touches an order already placed.

CREATE TABLE orders (
    id                  UUID PRIMARY KEY,                 -- chosen by the client: a retried checkout finds it
    customer_id         TEXT        NOT NULL,             -- Keycloak sub
    venue_id            UUID        NOT NULL,
    venue_name          TEXT        NOT NULL,
    pickup_lat          DOUBLE PRECISION NOT NULL,
    pickup_lng          DOUBLE PRECISION NOT NULL,
    prep_minutes        INT         NOT NULL,
    delivery_address    TEXT        NOT NULL,
    delivery_lat        DOUBLE PRECISION NOT NULL,
    delivery_lng        DOUBLE PRECISION NOT NULL,
    distance_m          INT         NOT NULL CHECK (distance_m >= 0),
    status              TEXT        NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    subtotal_cents      BIGINT      NOT NULL CHECK (subtotal_cents >= 0),
    delivery_fee_cents  BIGINT      NOT NULL CHECK (delivery_fee_cents >= 0),
    total_cents         BIGINT      NOT NULL,
    cancel_reason       TEXT,
    cancelled_by        TEXT CHECK (cancelled_by IN ('CUSTOMER', 'RESTAURANT', 'PLATFORM')),
    courier_id          TEXT,
    courier_status      TEXT CHECK (courier_status IN ('ASSIGNED', 'AT_PICKUP')),
    courier_eta_seconds INT,
    accepted_at         TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL,
    updated_at          TIMESTAMPTZ NOT NULL,
    version             INT         NOT NULL DEFAULT 0,   -- optimistic locking
    CHECK (total_cents = subtotal_cents + delivery_fee_cents),
    CHECK ((status = 'CANCELLED') = (cancel_reason IS NOT NULL))
);
CREATE INDEX orders_by_customer ON orders (customer_id, created_at DESC);
CREATE INDEX orders_open_by_venue ON orders (venue_id, created_at) WHERE status IN ('PLACED', 'ACCEPTED', 'READY');

CREATE TABLE order_lines (
    order_id         UUID   NOT NULL REFERENCES orders (id),
    line_no          INT    NOT NULL,
    menu_item_id     UUID   NOT NULL,
    name_snapshot    TEXT   NOT NULL,
    unit_price_cents BIGINT NOT NULL CHECK (unit_price_cents > 0),
    quantity         INT    NOT NULL CHECK (quantity BETWEEN 1 AND 20),
    PRIMARY KEY (order_id, line_no)
);

-- Every status change: who and when (support asks "who rejected this?").
CREATE TABLE order_status_history (
    id         BIGSERIAL PRIMARY KEY,
    order_id   UUID        NOT NULL REFERENCES orders (id),
    status     TEXT        NOT NULL,
    changed_by TEXT        NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX order_status_history_by_order ON order_status_history (order_id, id);

-- Transactional outbox, same shape as the other services; seq = publish order.
CREATE TABLE outbox (
    id             UUID PRIMARY KEY,
    aggregate_type TEXT        NOT NULL,
    aggregate_id   TEXT        NOT NULL,
    event_type     TEXT        NOT NULL,
    payload        JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL,
    published_at   TIMESTAMPTZ,
    seq            BIGSERIAL
);
CREATE INDEX idx_outbox_unpublished ON outbox (seq) WHERE published_at IS NULL;

-- Kafka events already handled (courier.dispatch, R3), so a redelivered one is ignored.
CREATE TABLE processed_events (
    event_id     UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL
);
