-- Demo restaurants around Tikkurila, Vantaa (fictional names), within a few hundred metres of the
-- Vantaa-1 dark store, so the same simulated couriers serve both. The demo kitchen user
-- venue@quickdrop.dev is invited to the first three; Curry Corner is someone else's (and closed),
-- to show the ownership check.

INSERT INTO venues (id, name, cuisine, address, lat, lng, is_open, prep_minutes) VALUES
  ('bee00000-0000-4000-8000-000000000001', 'Kuja Burger',        'burgers', 'Tikkurilantie 10, Vantaa', 60.2941, 25.0412, TRUE,  15),
  ('bee00000-0000-4000-8000-000000000002', 'Lotus Noodle House', 'noodles', 'Asematie 6, Vantaa',       60.2911, 25.0466, TRUE,  20),
  ('bee00000-0000-4000-8000-000000000003', 'Pizzeria Sole',      'pizza',   'Ratatie 11, Vantaa',       60.2958, 25.0489, TRUE,  18),
  ('bee00000-0000-4000-8000-000000000004', 'Curry Corner',       'indian',  'Kielotie 20, Vantaa',      60.2895, 25.0391, FALSE, 25);

INSERT INTO menu_items (id, venue_id, name, description, category, price_cents, available) VALUES
  ('bee10000-0000-4000-8000-000000000101', 'bee00000-0000-4000-8000-000000000001', 'Cheeseburger',      'Beef, cheddar, pickles',      'burgers', 1290, TRUE),
  ('bee10000-0000-4000-8000-000000000102', 'bee00000-0000-4000-8000-000000000001', 'Veggie burger',     'Oat patty, avocado',          'burgers', 1190, TRUE),
  ('bee10000-0000-4000-8000-000000000103', 'bee00000-0000-4000-8000-000000000001', 'Fries',             'With dill mayo',              'sides',    450, TRUE),
  ('bee10000-0000-4000-8000-000000000104', 'bee00000-0000-4000-8000-000000000001', 'Lemonade',          'Homemade',                    'drinks',   390, TRUE),
  ('bee10000-0000-4000-8000-000000000201', 'bee00000-0000-4000-8000-000000000002', 'Beef pho',          'Rice noodles, broth, herbs',  'soups',   1450, TRUE),
  ('bee10000-0000-4000-8000-000000000202', 'bee00000-0000-4000-8000-000000000002', 'Tofu pad thai',     'Peanuts, lime',               'noodles', 1390, TRUE),
  ('bee10000-0000-4000-8000-000000000203', 'bee00000-0000-4000-8000-000000000002', 'Spring rolls (4)',  'Sweet chili dip',             'sides',    690, TRUE),
  ('bee10000-0000-4000-8000-000000000204', 'bee00000-0000-4000-8000-000000000002', 'Jasmine tea',       '',                            'drinks',   350, FALSE),
  ('bee10000-0000-4000-8000-000000000301', 'bee00000-0000-4000-8000-000000000003', 'Margherita',        'Tomato, mozzarella, basil',   'pizza',   1190, TRUE),
  ('bee10000-0000-4000-8000-000000000302', 'bee00000-0000-4000-8000-000000000003', 'Diavola',           'Spicy salami, chili',         'pizza',   1390, TRUE),
  ('bee10000-0000-4000-8000-000000000303', 'bee00000-0000-4000-8000-000000000003', 'Tiramisu',          '',                            'dessert',  650, TRUE),
  ('bee10000-0000-4000-8000-000000000401', 'bee00000-0000-4000-8000-000000000004', 'Butter chicken',    'With rice and naan',          'mains',   1590, TRUE),
  ('bee10000-0000-4000-8000-000000000402', 'bee00000-0000-4000-8000-000000000004', 'Chana masala',      'Chickpeas, vegan',            'mains',   1290, TRUE);

INSERT INTO venue_invites (venue_id, email) VALUES
  ('bee00000-0000-4000-8000-000000000001', 'venue@quickdrop.dev'),
  ('bee00000-0000-4000-8000-000000000002', 'venue@quickdrop.dev'),
  ('bee00000-0000-4000-8000-000000000003', 'venue@quickdrop.dev');
