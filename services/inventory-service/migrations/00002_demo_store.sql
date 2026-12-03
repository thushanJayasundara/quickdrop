-- +goose Up
-- A demo dark store with an easy-to-type id, so the API can be tried right away.
INSERT INTO stores (id, name, lat, lng)
VALUES ('11111111-1111-1111-1111-111111111111', 'Vantaa-1', 60.2934, 25.0378)
ON CONFLICT (id) DO NOTHING;

-- +goose Down
DELETE FROM stores WHERE id = '11111111-1111-1111-1111-111111111111';
