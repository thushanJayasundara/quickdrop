# 0009: Orders are offered to couriers, one at a time

**Status:** accepted (2026-12-14). courier-service used to assign the nearest free courier at once.

## Context

Couriers are self-employed. They decide which jobs are worth riding for, so they must see what a
job pays and how far it goes **before** they take it. Assigning without asking leads to couriers
ignoring jobs, or going offline to dodge a bad one, which is worse for everyone.

## Decision

When an order needs a courier (grocery: packed; restaurant: accepted by the kitchen, so the courier
rides while the food cooks), courier-service **offers** it to the nearest free courier:

- The offer shows the **pay** and the **trip**: courier → pickup → customer, in road meters
  (straight line × 1.3). Pay = `PAY_BASE_CENTS` + `PAY_PER_KM_CENTS` × km, in integer cents.
  Grocery orders carry no customer address yet, so only the ride to the store counts for them.
- **One courier at a time**, `OFFER_TTL` (30 s) to answer. Accept → assigned (from here on exactly
  as before). Decline, no answer, or going offline → the next nearest courier who has not said no.
- When everyone nearby has said no, the retry job (every 5 s) starts a **new round** with everyone.
  A "no" is never followed by the same offer in the same second.
- A courier holds **at most one open offer** (unique partial index in Postgres, like the
  one-active-delivery rule), so two orders cannot be offered to the same person at once.
- Events on `courier.dispatch`: `CourierOffered` and `OfferDeclined` (reason DECLINED, EXPIRED or
  OFFLINE). notification-service pushes them to the courier's app over the existing WebSocket
  (`watch-offers`); the app also polls `GET /api/couriers/me/offer` every 5 s as a safety net.
- `DISPATCH_MODE=AUTO` keeps the old behaviour (assign at once), for load tests and comparison.

## Alternatives

- **Broadcast to everyone nearby, first to accept wins.** Simpler, but couriers race each other,
  the nearest courier often loses to a faster thumb, and every decline is invisible noise.
- **Offer only when the food is ready.** Food then waits for the courier; riding while the kitchen
  cooks is what keeps restaurant deliveries fast.

## Consequences

- Dispatch takes a little longer (up to 30 s per "no"). `courier_offer_answers_total{answer}`
  shows how often offers are declined or expire: many expiries mean couriers do not see the push.
- The pay a courier saw is stored with the delivery (`pay_cents`, `to_pickup_meters`,
  `to_dropoff_meters`), so it can be paid out exactly as offered later.
- Order-service, fulfillment and the customer's tracking are unchanged: they still start at
  `CourierAssigned`.
