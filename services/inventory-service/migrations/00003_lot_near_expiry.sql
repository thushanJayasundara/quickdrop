-- +goose Up

-- The store day on which a LotNearExpiry event was last written for this lot. The scan reports
-- each lot at most once per store day, so it can run every few minutes without flooding Kafka,
-- and catalog still hears again the next day (when a deeper markdown tier may apply).
ALTER TABLE stock_lots ADD COLUMN near_expiry_reported_on DATE;
CREATE INDEX idx_stock_lots_expiry_scan ON stock_lots (expires_on) WHERE quantity > 0;

-- Publish order = insert order. ORDER BY created_at, id is not enough: events written in the
-- same transaction share created_at, so their RANDOM uuid decided the order. A sequence is
-- strictly increasing (same fix as replenishment-service V3).
ALTER TABLE outbox ADD COLUMN seq BIGSERIAL;
DROP INDEX idx_outbox_unpublished;
CREATE INDEX idx_outbox_unpublished ON outbox (seq) WHERE published_at IS NULL;

-- +goose Down
DROP INDEX idx_outbox_unpublished;
ALTER TABLE outbox DROP COLUMN seq;
CREATE INDEX idx_outbox_unpublished ON outbox (created_at) WHERE published_at IS NULL;
DROP INDEX idx_stock_lots_expiry_scan;
ALTER TABLE stock_lots DROP COLUMN near_expiry_reported_on;
