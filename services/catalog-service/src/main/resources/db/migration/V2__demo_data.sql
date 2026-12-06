-- Demo data with the same ids as inventory (store Vantaa-1) and replenishment (milk), so the
-- requests.http demo works right away. A real catalog would be filled through the API.

INSERT INTO products (id, sku, name, category, shelf_life_days) VALUES
    ('22222222-2222-2222-2222-222222222222', 'MILK-1L', 'Milk 1 l', 'dairy', 10)
ON CONFLICT (id) DO NOTHING;

-- 2.49 € in Vantaa-1, with its first history row (the source of the EU "was" price).
INSERT INTO store_prices (store_id, product_id, base_cents, current_cents, current_source, current_label, version, updated_at)
VALUES ('11111111-1111-1111-1111-111111111111', '22222222-2222-2222-2222-222222222222', 249, 249, 'BASE', 'base price', 0, now())
ON CONFLICT (store_id, product_id) DO NOTHING;

INSERT INTO price_history (store_id, product_id, old_cents, new_cents, base_cents, source, label, changed_at)
VALUES ('11111111-1111-1111-1111-111111111111', '22222222-2222-2222-2222-222222222222', NULL, 249, 249, 'BASE', 'base price', now());

-- Dairy: 2 days or less left → −30 %, last day → −50 %.
INSERT INTO markdown_rules (category, days_before_expiry, discount_percent) VALUES
    ('dairy', 2, 30),
    ('dairy', 0, 50)
ON CONFLICT (category, days_before_expiry) DO NOTHING;
