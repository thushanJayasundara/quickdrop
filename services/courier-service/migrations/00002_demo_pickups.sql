-- +goose Up
-- The demo dark store (same id as in inventory, catalog and fulfillment), at Tikkurila, Vantaa.
INSERT INTO pickups (id, name, kind, lat, lng) VALUES
    ('11111111-1111-1111-1111-111111111111', 'Vantaa-1 (Tikkurila)', 'DARK_STORE', 60.2925, 25.0440)
ON CONFLICT (id) DO NOTHING;

-- +goose Down
DELETE FROM pickups WHERE id = '11111111-1111-1111-1111-111111111111';
