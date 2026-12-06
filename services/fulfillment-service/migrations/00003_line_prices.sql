-- +goose Up

-- Name and price of each line, copied from catalog at checkout (snapshot). Existing orders
-- were placed before prices existed: they keep an empty name and 0 cents.
ALTER TABLE order_lines
    ADD COLUMN name_snapshot    TEXT   NOT NULL DEFAULT '',
    ADD COLUMN unit_price_cents BIGINT NOT NULL DEFAULT 0 CHECK (unit_price_cents >= 0);

-- Publish order = insert order. ORDER BY created_at, id is not enough: events written in the
-- same transaction share created_at, so their RANDOM uuid decided the order. A sequence is
-- strictly increasing (same fix as inventory 00003 and replenishment V3).
ALTER TABLE outbox ADD COLUMN seq BIGSERIAL;
DROP INDEX IF EXISTS idx_outbox_unpublished;
CREATE INDEX idx_outbox_unpublished ON outbox (seq) WHERE published_at IS NULL;

-- +goose Down
DROP INDEX IF EXISTS idx_outbox_unpublished;
ALTER TABLE outbox DROP COLUMN seq;
CREATE INDEX idx_outbox_unpublished ON outbox (created_at) WHERE published_at IS NULL;
ALTER TABLE order_lines DROP COLUMN unit_price_cents, DROP COLUMN name_snapshot;
