-- catalog-service schema (catalog_db). Money is always BIGINT cents.

CREATE TABLE products (
    id              UUID PRIMARY KEY,
    sku             TEXT        NOT NULL UNIQUE,
    name            TEXT        NOT NULL,
    category        TEXT        NOT NULL,
    shelf_life_days INT CHECK (shelf_life_days IS NULL OR shelf_life_days >= 1),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_products_category ON products (category, sku);

-- The selling price of one product in one store (the StorePrice aggregate).
-- current_* is the result of the pricing rules, stored so reads (GetPrices) need no calculation.
CREATE TABLE store_prices (
    store_id       UUID        NOT NULL,
    product_id     UUID        NOT NULL REFERENCES products (id),
    base_cents     BIGINT      NOT NULL CHECK (base_cents > 0),
    current_cents  BIGINT      NOT NULL CHECK (current_cents > 0),
    current_source TEXT        NOT NULL CHECK (current_source IN ('BASE', 'CAMPAIGN', 'MARKDOWN')),
    current_label  TEXT        NOT NULL,
    version        INT         NOT NULL,
    updated_at     TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (store_id, product_id)
);
CREATE INDEX idx_store_prices_product ON store_prices (product_id);

-- Markdowns in force, part of the StorePrice aggregate: replaced together with it.
CREATE TABLE store_markdowns (
    store_id    UUID        NOT NULL,
    product_id  UUID        NOT NULL,
    lot_id      UUID        NOT NULL,
    percent     INT         NOT NULL CHECK (percent BETWEEN 1 AND 90),
    valid_until TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (store_id, product_id, lot_id),
    FOREIGN KEY (store_id, product_id) REFERENCES store_prices (store_id, product_id) ON DELETE CASCADE
);

-- A campaign is either "percent off" or "fixed price": exactly one of the two columns is set.
CREATE TABLE campaigns (
    id                UUID PRIMARY KEY,
    name              TEXT        NOT NULL,
    product_id        UUID        NOT NULL REFERENCES products (id),
    store_id          UUID,       -- NULL = every store
    discount_kind     TEXT        NOT NULL CHECK (discount_kind IN ('PERCENT_OFF', 'FIXED_PRICE')),
    percent_off       INT CHECK (percent_off BETWEEN 1 AND 90),
    fixed_price_cents BIGINT CHECK (fixed_price_cents > 0),
    starts_at         TIMESTAMPTZ NOT NULL,
    ends_at           TIMESTAMPTZ NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (ends_at > starts_at),
    CHECK ((discount_kind = 'PERCENT_OFF' AND percent_off IS NOT NULL AND fixed_price_cents IS NULL)
        OR (discount_kind = 'FIXED_PRICE' AND fixed_price_cents IS NOT NULL AND percent_off IS NULL))
);
CREATE INDEX idx_campaigns_product ON campaigns (product_id, ends_at);

-- "Dairy with 2 days or less left: −30 %". One rule per category and tier.
CREATE TABLE markdown_rules (
    category           TEXT NOT NULL,
    days_before_expiry INT  NOT NULL CHECK (days_before_expiry >= 0),
    discount_percent   INT  NOT NULL CHECK (discount_percent BETWEEN 1 AND 90),
    PRIMARY KEY (category, days_before_expiry)
);

-- Every change of the SELLING price. Append-only: the source for the EU reference price
-- ("lowest price of the last 30 days") and for "why did this cost 1.74 on Tuesday?".
CREATE TABLE price_history (
    id          BIGSERIAL PRIMARY KEY,
    store_id    UUID        NOT NULL,
    product_id  UUID        NOT NULL,
    old_cents   BIGINT,     -- NULL for the first price
    new_cents   BIGINT      NOT NULL,
    base_cents  BIGINT      NOT NULL,
    source      TEXT        NOT NULL,
    label       TEXT        NOT NULL,
    changed_at  TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_price_history ON price_history (store_id, product_id, changed_at);

-- Transactional outbox, same shape as the other services. seq from the start: publish order =
-- insert order (replenishment needed a V3 migration to learn this).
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

-- Kafka events already handled (LotNearExpiry in C3), so a redelivered one is ignored.
CREATE TABLE processed_events (
    event_id     UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL
);
