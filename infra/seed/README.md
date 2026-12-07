# Demo data

Three dark stores, 42 products and 8 restaurants, the same ids in every service.

| | Where it lives | How it gets there |
|---|---|---|
| Stores, products, prices, shelf locations, reorder policies, restaurants and menus | each service's own database | migrations, **generated** by `generate.py` from one list |
| Stock on the shelves | inventory-service | `npm run seed` in `e2e/`, through the inventory API (ledger, lots, events) |

Why two parts: no service has an API for stores or shelf locations (they are set up once per
store), and products need fixed ids that match across services (catalog's API makes random ids).
Stock is different: it should arrive the way real deliveries do, as lots with a best-before date.

## Stores

| Store | Area | Restaurants nearby |
|---|---|---|
| Vantaa-1 | Tikkurila | Kuja Burger, Lotus Noodle House, Pizzeria Sole, Curry Corner |
| Helsinki-1 | Kallio | Kallio Grill House, Bowl Station |
| Espoo-1 | Tapiola | Tapiola Thai, Green Fork |

`venue@quickdrop.dev` runs Kuja Burger, Lotus Noodle House, Pizzeria Sole, Kallio Grill House and Tapiola Thai.

## Change the data

```bash
cd "/Volumes/Project/Coding Project/GitHub/quickdrop"
python3 infra/seed/generate.py     # rewrites the migrations, e2e/seed/stock.json and frontend/src/shop/stores.ts
```

The generated migrations are already applied on an existing setup. For a change after that, add a
new migration with the next number instead of editing an applied one (Flyway checks checksums).

## Fill the shelves

```bash
cd "/Volumes/Project/Coding Project/GitHub/quickdrop/e2e"
npm run seed      # safe to run again: tops up to the target stock, adds a few short-dated lots for markdowns
```
