-- +goose Up

-- One grocery order in one dark store. version is for optimistic locking:
-- every UPDATE says "WHERE version = what I loaded" and bumps it.
CREATE TABLE orders (
    id            UUID PRIMARY KEY,
    store_id      UUID        NOT NULL,
    customer_id   UUID        NOT NULL,
    status        TEXT        NOT NULL
                  CHECK (status IN ('PLACED', 'PICKING', 'PICKED', 'PACKED', 'HANDED_OVER', 'CANCELLED')),
    picker_id     TEXT,
    courier_id    TEXT,
    cancel_reason TEXT,
    version       INT         NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL
);
-- The picker screen asks "open orders of my store, oldest first".
CREATE INDEX idx_orders_queue ON orders (store_id, status, created_at);
CREATE INDEX idx_orders_customer ON orders (customer_id, created_at DESC);

CREATE TABLE order_lines (
    order_id   UUID    NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    product_id UUID    NOT NULL,
    location   TEXT    NOT NULL DEFAULT '',
    ordered    INT     NOT NULL CHECK (ordered > 0),
    picked     INT     NOT NULL DEFAULT 0 CHECK (picked >= 0 AND picked <= ordered),
    short      BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (order_id, product_id)
);

-- Where each product sits in each dark store. Fulfillment owns the floor layout because
-- the walking order of the pick list is its job.
CREATE TABLE shelf_slots (
    store_id   UUID NOT NULL,
    product_id UUID NOT NULL,
    location   TEXT NOT NULL,
    PRIMARY KEY (store_id, product_id)
);

-- Transactional outbox: events are saved in the same transaction as the order change,
-- and a relay (F5) publishes them to Kafka.
CREATE TABLE outbox (
    id             UUID PRIMARY KEY,
    aggregate_type TEXT        NOT NULL,
    aggregate_id   TEXT        NOT NULL, -- also the Kafka key
    event_type     TEXT        NOT NULL,
    payload        JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL,
    published_at   TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox (created_at) WHERE published_at IS NULL;

-- +goose Down
DROP TABLE outbox;
DROP TABLE shelf_slots;
DROP TABLE order_lines;
DROP TABLE orders;
