-- +goose Up

-- Offer mode: an order is offered to ONE courier at a time, with the pay and the trip.
-- The courier accepts or declines; no answer in time counts as a no.
ALTER TABLE assignments DROP CONSTRAINT assignments_status_check;
ALTER TABLE assignments ADD CONSTRAINT assignments_status_check
    CHECK (status IN ('WAITING', 'OFFERED', 'ASSIGNED', 'AT_PICKUP', 'PICKED_UP', 'DELIVERED', 'CANCELLED'));

ALTER TABLE assignments
    ADD COLUMN dropoff_lat       DOUBLE PRECISION CHECK (dropoff_lat BETWEEN -90 AND 90),  -- the customer's door,
    ADD COLUMN dropoff_lng       DOUBLE PRECISION CHECK (dropoff_lng BETWEEN -180 AND 180), -- NULL when not known
    ADD COLUMN offered_to        UUID REFERENCES couriers (id),
    ADD COLUMN offered_at        TIMESTAMPTZ,
    ADD COLUMN offer_expires_at  TIMESTAMPTZ,
    ADD COLUMN to_pickup_meters  INT    NOT NULL DEFAULT 0, -- the trip offered (road estimate) and kept once accepted
    ADD COLUMN to_dropoff_meters INT    NOT NULL DEFAULT 0,
    ADD COLUMN pay_cents         BIGINT NOT NULL DEFAULT 0 CHECK (pay_cents >= 0), -- money is integer cents
    ADD COLUMN offers            INT    NOT NULL DEFAULT 0,
    ADD COLUMN declined_by       TEXT[] NOT NULL DEFAULT '{}', -- couriers who said no in this round
    ADD CONSTRAINT offered_has_courier_and_deadline
        CHECK (status <> 'OFFERED' OR (offered_to IS NOT NULL AND offer_expires_at IS NOT NULL));

-- Safety net in the database: a courier decides on ONE offer at a time.
CREATE UNIQUE INDEX uq_assignments_one_offer_per_courier ON assignments (offered_to) WHERE status = 'OFFERED';

-- The expiry job reads offers past their deadline.
CREATE INDEX idx_assignments_offer_deadline ON assignments (offer_expires_at) WHERE status = 'OFFERED';

-- +goose Down
DROP INDEX idx_assignments_offer_deadline;
DROP INDEX uq_assignments_one_offer_per_courier;
UPDATE assignments SET status = 'WAITING' WHERE status = 'OFFERED';
ALTER TABLE assignments
    DROP CONSTRAINT offered_has_courier_and_deadline,
    DROP COLUMN declined_by, DROP COLUMN offers, DROP COLUMN pay_cents, DROP COLUMN to_dropoff_meters,
    DROP COLUMN to_pickup_meters, DROP COLUMN offer_expires_at, DROP COLUMN offered_at, DROP COLUMN offered_to,
    DROP COLUMN dropoff_lng, DROP COLUMN dropoff_lat;
ALTER TABLE assignments DROP CONSTRAINT assignments_status_check;
ALTER TABLE assignments ADD CONSTRAINT assignments_status_check
    CHECK (status IN ('WAITING', 'ASSIGNED', 'AT_PICKUP', 'PICKED_UP', 'DELIVERED', 'CANCELLED'));
