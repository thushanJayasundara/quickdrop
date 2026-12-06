-- replenishment-service schema. One database for everything an event touches (ADR 0008).

-- Every Kafka event handled, so a redelivered one is ignored (idempotent consumer).
CREATE TABLE processed_events (
    event_id     UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL
);

-- Units sold per store, product and store day. One row per day, so the table stays small.
CREATE TABLE daily_sales (
    store_id   UUID NOT NULL,
    product_id UUID NOT NULL,
    day        DATE NOT NULL,
    quantity   INT  NOT NULL CHECK (quantity >= 0),
    PRIMARY KEY (store_id, product_id, day)
);

-- How each product is replenished in each store.
CREATE TABLE reorder_policies (
    store_id           UUID             NOT NULL,
    product_id         UUID             NOT NULL,
    lead_time_days     INT              NOT NULL CHECK (lead_time_days >= 0),
    review_period_days INT              NOT NULL CHECK (review_period_days >= 1),
    service_level_z    DOUBLE PRECISION NOT NULL CHECK (service_level_z >= 0),
    pack_size          INT              NOT NULL CHECK (pack_size >= 1),
    min_order_packs    INT              NOT NULL CHECK (min_order_packs >= 1),
    PRIMARY KEY (store_id, product_id)
);

CREATE TABLE purchase_orders (
    id                UUID PRIMARY KEY,
    store_id          UUID        NOT NULL,
    product_id        UUID        NOT NULL,
    quantity          INT         NOT NULL CHECK (quantity > 0),
    status            TEXT        NOT NULL CHECK (status IN ('SUGGESTED', 'ORDERED', 'RECEIVED', 'CANCELLED')),
    reason            TEXT        NOT NULL,
    decided_by        TEXT,
    received_quantity INT,
    version           INT         NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL,
    updated_at        TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_po_store ON purchase_orders (store_id, created_at DESC);
CREATE INDEX idx_po_open ON purchase_orders (store_id, product_id) WHERE status IN ('SUGGESTED', 'ORDERED');
-- At most ONE open suggestion per product and store, enforced by the database: two parallel
-- checks can never create two suggestions, whatever happens in the application.
CREATE UNIQUE INDEX uq_po_one_suggestion ON purchase_orders (store_id, product_id) WHERE status = 'SUGGESTED';

-- Transactional outbox, same shape as the Go services.
CREATE TABLE outbox (
    id             UUID PRIMARY KEY,
    aggregate_type TEXT        NOT NULL,
    aggregate_id   TEXT        NOT NULL,
    event_type     TEXT        NOT NULL,
    payload        JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL,
    published_at   TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox (created_at) WHERE published_at IS NULL;
