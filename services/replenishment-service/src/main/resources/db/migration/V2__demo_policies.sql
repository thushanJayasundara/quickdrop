-- Reorder policies in the demo dark store (same ids as inventory and fulfillment demo data).
INSERT INTO reorder_policies (store_id, product_id, lead_time_days, review_period_days, service_level_z, pack_size, min_order_packs)
VALUES
    -- milk: delivered 2 days after ordering, trays of 12
    ('11111111-1111-1111-1111-111111111111', '22222222-2222-2222-2222-222222222222', 2, 1, 1.65, 12, 1),
    -- bread: baked daily, delivered next day, crates of 10
    ('11111111-1111-1111-1111-111111111111', '33333333-3333-3333-3333-333333333333', 1, 1, 1.65, 10, 1)
ON CONFLICT DO NOTHING;
