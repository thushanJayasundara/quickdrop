-- Bread for the fulfillment demo (same id as in fulfillment and inventory), so a demo order of
-- milk + bread gets prices from catalog. V2 is already applied on existing databases, hence a V3.

INSERT INTO products (id, sku, name, category, shelf_life_days) VALUES
    ('33333333-3333-3333-3333-333333333333', 'RYE-BREAD-500G', 'Rye bread 500 g', 'bakery', 4)
ON CONFLICT (id) DO NOTHING;

INSERT INTO store_prices (store_id, product_id, base_cents, current_cents, current_source, current_label, version, updated_at)
VALUES ('11111111-1111-1111-1111-111111111111', '33333333-3333-3333-3333-333333333333', 299, 299, 'BASE', 'base price', 0, now())
ON CONFLICT (store_id, product_id) DO NOTHING;

INSERT INTO price_history (store_id, product_id, old_cents, new_cents, base_cents, source, label, changed_at)
SELECT '11111111-1111-1111-1111-111111111111', '33333333-3333-3333-3333-333333333333', NULL, 299, 299, 'BASE', 'base price', now()
WHERE NOT EXISTS (SELECT 1 FROM price_history
                   WHERE store_id = '11111111-1111-1111-1111-111111111111'
                     AND product_id = '33333333-3333-3333-3333-333333333333');
