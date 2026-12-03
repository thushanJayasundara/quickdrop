-- +goose Up

CREATE TABLE stores (
    id   UUID PRIMARY KEY,
    name TEXT NOT NULL,
    lat  DOUBLE PRECISION,
    lng  DOUBLE PRECISION
);

-- One row per product per store. The CHECKs are a last safety net under the Go rules:
-- even a bug in our code cannot store negative stock.
CREATE TABLE stock_items (
    store_id   UUID        NOT NULL REFERENCES stores (id),
    product_id UUID        NOT NULL,
    on_hand    INT         NOT NULL DEFAULT 0 CHECK (on_hand >= 0),
    reserved   INT         NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    version    BIGINT      NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (store_id, product_id)
);

-- Each delivery with its own expiry date (FEFO picking, markdown pricing).
CREATE TABLE stock_lots (
    id          UUID PRIMARY KEY,
    store_id    UUID        NOT NULL,
    product_id  UUID        NOT NULL,
    quantity    INT         NOT NULL CHECK (quantity >= 0),
    expires_on  DATE        NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (store_id, product_id) REFERENCES stock_items (store_id, product_id)
);
CREATE INDEX idx_stock_lots_fefo ON stock_lots (store_id, product_id, expires_on, received_at) WHERE quantity > 0;

-- The ledger: rows are only inserted, never updated or deleted.
CREATE TABLE stock_movements (
    id         UUID PRIMARY KEY,
    store_id   UUID        NOT NULL,
    product_id UUID        NOT NULL,
    delta      INT         NOT NULL CHECK (delta <> 0),
    reason     TEXT        NOT NULL,
    ref_id     UUID,
    at         TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_stock_movements_item ON stock_movements (store_id, product_id, at);

-- Where each product sits, so fulfillment can sort a pick list into walking order.
CREATE TABLE shelf_locations (
    store_id      UUID NOT NULL REFERENCES stores (id),
    product_id    UUID NOT NULL,
    aisle         TEXT NOT NULL,
    bay           INT  NOT NULL,
    walk_sequence INT  NOT NULL,
    PRIMARY KEY (store_id, product_id)
);

CREATE TABLE reservations (
    id         UUID PRIMARY KEY,
    order_id   UUID        NOT NULL UNIQUE, -- one reservation per order: makes retries safe
    store_id   UUID        NOT NULL REFERENCES stores (id),
    status     TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
-- The expiry job only ever looks at pending ones, so the index only holds those.
CREATE INDEX idx_reservations_pending_expiry ON reservations (expires_at) WHERE status = 'PENDING';

CREATE TABLE reservation_lines (
    reservation_id UUID NOT NULL REFERENCES reservations (id) ON DELETE CASCADE,
    product_id     UUID NOT NULL,
    quantity       INT  NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (reservation_id, product_id)
);

-- Transactional outbox: events are saved in the same transaction as the change,
-- and a relay (G4) publishes them to Kafka.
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
DROP TABLE reservation_lines;
DROP TABLE reservations;
DROP TABLE shelf_locations;
DROP TABLE stock_movements;
DROP TABLE stock_lots;
DROP TABLE stock_items;
DROP TABLE stores;
