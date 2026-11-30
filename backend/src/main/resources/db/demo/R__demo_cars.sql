INSERT INTO cars (brand, model, car_number, fuel_level, latitude, longitude, price_per_minute, is_serviceable, is_locked)
VALUES ('Toyota', 'Camry', 'А101АА178', 72, 59.934300, 30.335100, 12.00, true, true),
       ('Kia', 'Rio', 'А102АА178', 48, 59.958200, 30.318000, 9.50, true, true),
       ('Hyundai', 'Solaris', 'А103АА178', 85, 59.907100, 30.305700, 10.00, false, true)
ON CONFLICT (car_number) DO NOTHING;
