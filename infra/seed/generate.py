#!/usr/bin/env python3
"""
Generates the demo master data for every service from ONE list, so the ids always match.

  python3 infra/seed/generate.py          # from the repo root; rewrites the files below

Each service gets its own migration (database per service: no service reads another's tables):

  catalog-service        products, store prices (+ first price-history row), markdown rules
  inventory-service      stores, shelf locations (aisle, bay, walking order)
  fulfillment-service    shelf slots (the location printed on the pick list)
  courier-service        the dark stores as pickup points
  replenishment-service  reorder policies (lead time, pack size)
  venue-service          4 more restaurants and fuller menus for all 8

and two files for the clients:

  e2e/seed/stock.json            what `npm run seed` puts on the shelves (through the inventory API)
  frontend/src/shop/stores.ts    the stores the shop, picker and ops screens can choose from

Stock is NOT here on purpose: it goes through the inventory API (ledger, lots, events), like real
deliveries. Every INSERT is ON CONFLICT DO NOTHING, so a migration never breaks an existing setup.
"""
import json
import pathlib
import sys

ROOT = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else ".").resolve()

# ---------------------------------------------------------------- stores

STORES = [
    # id, name, short name, address, lat, lng, price factor (city centre a little dearer)
    ("11111111-1111-1111-1111-111111111111", "Vantaa-1 (Tikkurila)", "Vantaa-1", "Ratatie 5, Vantaa",    60.2925, 25.0440, 1.00),
    ("5eed0001-0000-4000-8000-000000000002", "Helsinki-1 (Kallio)",  "Helsinki-1", "Hämeentie 30, Helsinki", 60.1841, 24.9510, 1.06),
    ("5eed0001-0000-4000-8000-000000000003", "Espoo-1 (Tapiola)",    "Espoo-1",   "Tapiontori 3, Espoo",   60.1757, 24.8054, 1.03),
]

# ---------------------------------------------------------------- products
# Aisles follow the walk through the store: dry goods first, chilled and frozen last,
# so cold food spends the least time in the basket.
AISLES = {"household": "A", "drinks": "B", "pantry": "C", "snacks": "D", "bakery": "E",
          "fruit-veg": "F", "dairy": "G", "meat-fish": "H", "frozen": "J"}

# category: lead time days, pack size, target stock per store
SUPPLY = {"dairy": (2, 12, 40), "bakery": (1, 10, 25), "fruit-veg": (1, 10, 40), "meat-fish": (2, 8, 20),
          "pantry": (4, 12, 30), "drinks": (3, 12, 48), "snacks": (4, 12, 30), "frozen": (4, 8, 20),
          "household": (5, 6, 15)}

def pid(n: int) -> str:
    return f"5eed1000-0000-4000-8000-{n:012d}"

PRODUCTS = [
    # id, sku, name, category, shelf life days (None = does not go off), base price cents
    ("22222222-2222-2222-2222-222222222222", "MILK-1L",        "Milk 1 l",                 "dairy", 10, 249),
    ("33333333-3333-3333-3333-333333333333", "RYE-BREAD-500G", "Rye bread 500 g",          "bakery", 4, 299),
    ("44444444-4444-4444-4444-444444444444", "EGGS-10",        "Eggs 10 pcs",              "dairy", 28, 389),
    ("55555555-5555-5555-5555-555555555555", "BANANAS-1KG",    "Bananas 1 kg",             "fruit-veg", 6, 229),
    (pid(1),  "OAT-DRINK-1L",     "Oat drink 1 l",            "dairy", 90, 219),
    (pid(2),  "YOGHURT-NAT-1KG",  "Natural yoghurt 1 kg",     "dairy", 21, 279),
    (pid(3),  "BUTTER-500G",      "Butter 500 g",             "dairy", 60, 549),
    (pid(4),  "EDAM-SLICED-300G", "Edam cheese slices 300 g", "dairy", 45, 419),
    (pid(5),  "QUARK-250G",       "Quark 250 g",              "dairy", 21, 129),
    (pid(6),  "KARELIAN-PIES-6",  "Karelian pies 6 pcs",      "bakery", 5, 349),
    (pid(7),  "TOAST-WHITE-500G", "Toast bread 500 g",        "bakery", 6, 219),
    (pid(8),  "CINNAMON-BUNS-4",  "Cinnamon buns 4 pcs",      "bakery", 3, 399),
    (pid(9),  "APPLES-1KG",       "Apples 1 kg",              "fruit-veg", 21, 289),
    (pid(10), "POTATOES-2KG",     "Potatoes 2 kg",            "fruit-veg", 30, 249),
    (pid(11), "TOMATOES-500G",    "Tomatoes 500 g",           "fruit-veg", 7, 299),
    (pid(12), "CUCUMBER",         "Cucumber",                 "fruit-veg", 7, 149),
    (pid(13), "CARROTS-1KG",      "Carrots 1 kg",             "fruit-veg", 30, 159),
    (pid(14), "BLUEBERRIES-250G", "Blueberries 250 g",        "fruit-veg", 5, 449),
    (pid(15), "CHICKEN-FILLET-400G", "Chicken fillet strips 400 g", "meat-fish", 7, 599),
    (pid(16), "MINCED-BEEF-400G", "Minced beef 400 g",        "meat-fish", 5, 549),
    (pid(17), "SALMON-FILLET-300G", "Salmon fillet 300 g",    "meat-fish", 6, 899),
    (pid(18), "HAM-SLICED-300G",  "Ham slices 300 g",         "meat-fish", 21, 399),
    (pid(19), "OATMEAL-1KG",      "Rolled oats 1 kg",         "pantry", 365, 179),
    (pid(20), "PASTA-500G",       "Pasta 500 g",              "pantry", 730, 149),
    (pid(21), "RICE-1KG",         "Jasmine rice 1 kg",        "pantry", 730, 329),
    (pid(22), "COFFEE-500G",      "Coffee, light roast 500 g", "pantry", 365, 699),
    (pid(23), "TOMATO-SAUCE-500G", "Tomato sauce 500 g",      "pantry", 540, 199),
    (pid(24), "RYE-CRISPBREAD",   "Rye crispbread 250 g",     "pantry", 365, 189),
    (pid(25), "MINERAL-WATER-1_5L", "Sparkling water 1.5 l",  "drinks", 365, 129),
    (pid(26), "ORANGE-JUICE-1L",  "Orange juice 1 l",         "drinks", 30, 299),
    (pid(27), "COLA-1_5L",        "Cola 1.5 l",               "drinks", 270, 249),
    (pid(28), "LINGONBERRY-DRINK-1L", "Lingonberry drink 1 l", "drinks", 180, 269),
    (pid(29), "POTATO-CHIPS-275G", "Potato chips 275 g",      "snacks", 120, 349),
    (pid(30), "LIQUORICE-200G",   "Salty liquorice 200 g",    "snacks", 365, 279),
    (pid(31), "MILK-CHOCOLATE-200G", "Milk chocolate 200 g",  "snacks", 270, 399),
    (pid(32), "MIXED-NUTS-200G",  "Mixed nuts 200 g",         "snacks", 270, 449),
    (pid(33), "FROZEN-PIZZA",     "Frozen pizza 350 g",       "frozen", 270, 349),
    (pid(34), "FROZEN-BERRIES-1KG", "Frozen berry mix 1 kg",  "frozen", 365, 599),
    (pid(35), "ICE-CREAM-1L",     "Vanilla ice cream 1 l",    "frozen", 365, 449),
    (pid(36), "DISH-SOAP-500ML",  "Dish soap 500 ml",         "household", None, 249),
    (pid(37), "TOILET-PAPER-8",   "Toilet paper 8 rolls",     "household", None, 549),
    (pid(38), "DISHWASHER-TABS-40", "Dishwasher tablets 40 pcs", "household", None, 899),
]

# Markdown rules: how much off when a lot is close to its best-before date.
MARKDOWNS = [("dairy", 2, 30), ("dairy", 0, 50), ("bakery", 1, 30), ("bakery", 0, 50),
             ("fruit-veg", 1, 30), ("meat-fish", 1, 30), ("meat-fish", 0, 50)]

# ---------------------------------------------------------------- restaurants
# The first four exist (venue-service V2); this adds dishes to them and four new restaurants,
# two near each new dark store, so the simulated couriers there have food to carry too.

def vid(n: int) -> str:
    return f"bee00000-0000-4000-8000-{n:012d}"

def mid(venue: int, n: int) -> str:
    return f"bee10000-0000-4000-8000-{venue * 100 + n:012d}"

NEW_VENUES = [
    # n, name, cuisine, address, lat, lng, open, prep minutes
    (5, "Kallio Grill House", "grill",  "Vaasankatu 9, Helsinki",    60.1863, 24.9531, True, 15),
    (6, "Bowl Station",       "bowls",  "Fleminginkatu 4, Helsinki", 60.1852, 24.9488, True, 12),
    (7, "Tapiola Thai",       "thai",   "Kauppamiehentie 1, Espoo",  60.1769, 24.8061, True, 20),
    (8, "Green Fork",         "salads", "Merituulentie 2, Espoo",    60.1749, 24.8032, True, 10),
]

MENU = {
    # venue n: [(item n, name, description, category, price cents, available)]; 1..4 new dishes only
    1: [(5, "Double bacon burger", "Two patties, bacon, smoked cheese", "burgers", 1590, True),
        (6, "Sweet potato fries", "With chipotle mayo", "sides", 550, True),
        (7, "Chocolate shake", "", "drinks", 590, True)],
    2: [(5, "Chicken ramen", "Soy broth, egg, spring onion", "soups", 1490, True),
        (6, "Gyoza (6)", "Pork and cabbage", "sides", 750, True),
        (7, "Mango sticky rice", "", "dessert", 650, True)],
    3: [(4, "Quattro formaggi", "Four cheeses", "pizza", 1490, True),
        (5, "Funghi", "Mushrooms, mozzarella, thyme", "pizza", 1290, True),
        (6, "Garlic bread", "", "sides", 490, True),
        (7, "San Pellegrino", "", "drinks", 350, True)],
    4: [(3, "Lamb rogan josh", "With rice", "mains", 1690, True),
        (4, "Garlic naan", "", "sides", 350, True),
        (5, "Mango lassi", "", "drinks", 450, True)],
    5: [(1, "Grilled chicken plate", "Fries, salad, garlic sauce", "mains", 1390, True),
        (2, "Halloumi plate", "Fries, salad, mint yoghurt", "mains", 1290, True),
        (3, "Lamb skewer", "Rice, grilled vegetables", "mains", 1590, True),
        (4, "Side salad", "", "sides", 450, True),
        (5, "Ayran", "Salted yoghurt drink", "drinks", 300, True)],
    6: [(1, "Salmon poke", "Rice, edamame, avocado, sesame", "bowls", 1450, True),
        (2, "Tofu teriyaki bowl", "Rice, broccoli, pickled ginger", "bowls", 1290, True),
        (3, "Chicken katsu bowl", "Curry sauce, cabbage", "bowls", 1390, True),
        (4, "Miso soup", "", "sides", 390, True),
        (5, "Matcha lemonade", "", "drinks", 450, True)],
    7: [(1, "Green curry", "Chicken, Thai basil, rice", "mains", 1450, True),
        (2, "Pad kra pao", "Pork, holy basil, fried egg", "mains", 1390, True),
        (3, "Tom yum soup", "Shrimp, lemongrass", "soups", 1290, True),
        (4, "Thai iced tea", "", "drinks", 450, True)],
    8: [(1, "Caesar salad", "Chicken, parmesan, croutons", "salads", 1290, True),
        (2, "Falafel salad", "Hummus, pickled onion", "salads", 1190, True),
        (3, "Smoked salmon salad", "Potatoes, dill, egg", "salads", 1450, True),
        (4, "Rye roll", "", "sides", 250, True),
        (5, "Berry smoothie", "", "drinks", 550, True)],
}

# venue@quickdrop.dev runs a kitchen in each area; Curry Corner stays someone else's.
INVITE_VENUE_USER = [5, 7]

# ---------------------------------------------------------------- helpers

def q(s) -> str:
    if s is None:
        return "NULL"
    if isinstance(s, bool):
        return "TRUE" if s else "FALSE"
    if isinstance(s, (int, float)):
        return str(s)
    return "'" + str(s).replace("'", "''") + "'"

def price_in(store, base: int) -> int:
    """Base price times the store's factor, ending in 9 like shop prices do."""
    p = round(base * store[6])
    return max(9, p - p % 10 + 9) if store[6] != 1.0 else base

def slot(store_index: int, product_index: int, category: str):
    """Aisle by category, bay by position in the category; a store-specific level makes
    the three floor plans differ a little. walk = order of the walk through the store."""
    same = [p for p in PRODUCTS if p[3] == category]
    bay = [p[0] for p in same].index(PRODUCTS[product_index][0]) + 1
    aisle = AISLES[category]
    level = (product_index + store_index) % 3 + 1
    walk = list(AISLES.values()).index(aisle) * 100 + bay * 10 + level
    return aisle, bay, level, walk

HEADER = "-- GENERATED by infra/seed/generate.py: edit that file, not this one.\n"

def write(rel: str, text: str):
    path = ROOT / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    print("wrote", rel)

def goose(up: str, down: str) -> str:
    return HEADER + "-- +goose Up\n" + up + "\n-- +goose Down\n" + down

# ---------------------------------------------------------------- catalog-service

def catalog() -> str:
    out = [HEADER, "-- The demo product range and its prices in the three dark stores.\n"]
    out.append("INSERT INTO products (id, sku, name, category, shelf_life_days) VALUES\n" + ",\n".join(
        f"  ({q(p[0])}, {q(p[1])}, {q(p[2])}, {q(p[3])}, {q(p[4])})" for p in PRODUCTS) + "\nON CONFLICT DO NOTHING;\n")
    rows = [(s[0], p[0], price_in(s, p[5])) for s in STORES for p in PRODUCTS]
    out.append("\nINSERT INTO store_prices (store_id, product_id, base_cents, current_cents, current_source, current_label, version, updated_at) VALUES\n"
               + ",\n".join(f"  ({q(s)}, {q(p)}, {c}, {c}, 'BASE', 'base price', 0, now())" for s, p, c in rows)
               + "\nON CONFLICT (store_id, product_id) DO NOTHING;\n")
    out.append("\n-- The first history row of each price (the source of the EU \"lowest price in 30 days\").\n"
               "INSERT INTO price_history (store_id, product_id, old_cents, new_cents, base_cents, source, label, changed_at)\n"
               "SELECT v.store_id::uuid, v.product_id::uuid, NULL, v.cents, v.cents, 'BASE', 'base price', now()\nFROM (VALUES\n"
               + ",\n".join(f"  ({q(s)}, {q(p)}, {c})" for s, p, c in rows)
               + "\n) AS v (store_id, product_id, cents)\n"
               "WHERE NOT EXISTS (SELECT 1 FROM price_history h WHERE h.store_id = v.store_id::uuid AND h.product_id = v.product_id::uuid);\n")
    out.append("\nINSERT INTO markdown_rules (category, days_before_expiry, discount_percent) VALUES\n"
               + ",\n".join(f"  ({q(c)}, {d}, {pc})" for c, d, pc in MARKDOWNS) + "\nON CONFLICT DO NOTHING;\n")
    return "".join(out)

# ---------------------------------------------------------------- inventory-service

def inventory() -> str:
    up = ["-- The three dark stores and where each product sits in them.\n"]
    up.append("INSERT INTO stores (id, name, lat, lng) VALUES\n" + ",\n".join(
        f"  ({q(s[0])}, {q(s[2])}, {s[4]}, {s[5]})" for s in STORES) + "\nON CONFLICT (id) DO NOTHING;\n")
    rows = []
    for si, s in enumerate(STORES):
        for pi, p in enumerate(PRODUCTS):
            aisle, bay, _level, walk = slot(si, pi, p[3])
            rows.append(f"  ({q(s[0])}, {q(p[0])}, {q(aisle)}, {bay}, {walk})")
    up.append("\nINSERT INTO shelf_locations (store_id, product_id, aisle, bay, walk_sequence) VALUES\n"
              + ",\n".join(rows) + "\nON CONFLICT (store_id, product_id) DO NOTHING;\n")
    new = ", ".join(q(s[0]) for s in STORES[1:])
    down = (f"DELETE FROM shelf_locations WHERE product_id::text LIKE '5eed1000-%' OR store_id IN ({new});\n"
            f"DELETE FROM stores WHERE id IN ({new}) AND NOT EXISTS (SELECT 1 FROM stock_items i WHERE i.store_id = stores.id);\n")
    return goose("".join(up), down)

# ---------------------------------------------------------------- fulfillment-service

def fulfillment() -> str:
    rows = []
    for si, s in enumerate(STORES):
        for pi, p in enumerate(PRODUCTS):
            aisle, bay, level, _walk = slot(si, pi, p[3])
            rows.append(f"  ({q(s[0])}, {q(p[0])}, {q(f'{aisle}-{bay:02d}-{level}')})")
    up = ("-- Shelf slots in the three dark stores (the pick list is sorted by them).\n"
          "INSERT INTO shelf_slots (store_id, product_id, location) VALUES\n" + ",\n".join(rows)
          + "\nON CONFLICT (store_id, product_id) DO NOTHING;\n")
    new = ", ".join(q(s[0]) for s in STORES[1:])
    return goose(up, f"DELETE FROM shelf_slots WHERE product_id::text LIKE '5eed1000-%' OR store_id IN ({new});\n")

# ---------------------------------------------------------------- courier-service

def courier() -> str:
    up = ("-- The new dark stores as pickup points (restaurants arrive with their OrderAccepted events).\n"
          "INSERT INTO pickups (id, name, kind, lat, lng) VALUES\n" + ",\n".join(
              f"  ({q(s[0])}, {q(s[1])}, 'DARK_STORE', {s[4]}, {s[5]})" for s in STORES[1:])
          + "\nON CONFLICT (id) DO NOTHING;\n")
    new = ", ".join(q(s[0]) for s in STORES[1:])
    return goose(up, f"DELETE FROM pickups WHERE id IN ({new}) AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.pickup_id = pickups.id);\n")

# ---------------------------------------------------------------- replenishment-service

def replenishment() -> str:
    rows = []
    for s in STORES:
        for p in PRODUCTS:
            lead, pack, _target = SUPPLY[p[3]]
            rows.append(f"  ({q(s[0])}, {q(p[0])}, {lead}, 1, 1.65, {pack}, 1)")
    return (HEADER + "-- Reorder policies for every product in every store: lead time and pack size by category,\n"
            "-- 95 % service level (z = 1.65), reviewed daily.\n"
            "INSERT INTO reorder_policies (store_id, product_id, lead_time_days, review_period_days, service_level_z, pack_size, min_order_packs) VALUES\n"
            + ",\n".join(rows) + "\nON CONFLICT DO NOTHING;\n")

# ---------------------------------------------------------------- venue-service

def venue() -> str:
    out = [HEADER, "-- Four more restaurants (two in Kallio, two in Tapiola) and fuller menus for all eight.\n"]
    out.append("INSERT INTO venues (id, name, cuisine, address, lat, lng, is_open, prep_minutes) VALUES\n" + ",\n".join(
        f"  ({q(vid(n))}, {q(name)}, {q(c)}, {q(a)}, {lat}, {lng}, {q(o)}, {m})" for n, name, c, a, lat, lng, o, m in NEW_VENUES)
        + "\nON CONFLICT (id) DO NOTHING;\n")
    items = [f"  ({q(mid(v, n))}, {q(vid(v))}, {q(name)}, {q(d)}, {q(c)}, {p}, {q(a)})"
             for v, dishes in MENU.items() for n, name, d, c, p, a in dishes]
    out.append("\nINSERT INTO menu_items (id, venue_id, name, description, category, price_cents, available) VALUES\n"
               + ",\n".join(items) + "\nON CONFLICT (id) DO NOTHING;\n")
    out.append("\n-- The demo kitchen user runs one restaurant in each new area too.\n"
               "INSERT INTO venue_invites (venue_id, email) VALUES\n" + ",\n".join(
                   f"  ({q(vid(n))}, 'venue@quickdrop.dev')" for n in INVITE_VENUE_USER) + "\nON CONFLICT DO NOTHING;\n")
    return "".join(out)

# ---------------------------------------------------------------- clients

def stock_json() -> str:
    items = []
    for p in PRODUCTS:
        _lead, _pack, target = SUPPLY[p[3]]
        items.append({"productId": p[0], "sku": p[1], "name": p[2], "category": p[3],
                      "shelfLifeDays": p[4] or 3650, "target": target})
    return json.dumps({"stores": [{"id": s[0], "name": s[1]} for s in STORES], "products": items}, indent=2, ensure_ascii=False) + "\n"

def stores_ts() -> str:
    rows = "\n".join(f'  {{ id: "{s[0]}", name: "{s[1]}", address: "{s[3]}", lat: {s[4]}, lng: {s[5]} }},' for s in STORES)
    return ("// GENERATED by infra/seed/generate.py: edit that file, not this one.\n\n"
            "export type Store = { id: string; name: string; address: string; lat: number; lng: number };\n\n"
            "/** The dark stores (the same ids in every service's seed data). */\n"
            f"export const STORES: Store[] = [\n{rows}\n];\n")

if __name__ == "__main__":
    write("services/catalog-service/src/main/resources/db/migration/V4__seed_products.sql", catalog())
    write("services/inventory-service/migrations/00004_seed_stores.sql", inventory())
    write("services/fulfillment-service/migrations/00004_seed_shelf_slots.sql", fulfillment())
    write("services/courier-service/migrations/00003_seed_pickups.sql", courier())
    write("services/replenishment-service/src/main/resources/db/migration/V4__seed_policies.sql", replenishment())
    write("services/venue-service/src/main/resources/db/migration/V3__seed_venues.sql", venue())
    write("e2e/seed/stock.json", stock_json())
    write("frontend/src/shop/stores.ts", stores_ts())
    print(f"{len(STORES)} stores, {len(PRODUCTS)} products, {len(NEW_VENUES) + 4} restaurants, "
          f"{sum(len(d) for d in MENU.values())} new dishes")
