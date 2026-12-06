-- +goose Up
-- Shelf slots in the demo dark store (same ids as inventory-service's demo data),
-- so an order can be tried right away.
INSERT INTO shelf_slots (store_id, product_id, location) VALUES
    ('11111111-1111-1111-1111-111111111111', '22222222-2222-2222-2222-222222222222', 'A-02-1'), -- milk
    ('11111111-1111-1111-1111-111111111111', '33333333-3333-3333-3333-333333333333', 'B-05-2'), -- bread
    ('11111111-1111-1111-1111-111111111111', '44444444-4444-4444-4444-444444444444', 'A-07-3'), -- eggs
    ('11111111-1111-1111-1111-111111111111', '55555555-5555-5555-5555-555555555555', 'C-01-1')  -- bananas
ON CONFLICT (store_id, product_id) DO NOTHING;

-- +goose Down
DELETE FROM shelf_slots WHERE store_id = '11111111-1111-1111-1111-111111111111';
