-- A tariff is below 10^8 and the rounded minutes of a Java Duration are below 10^18.
ALTER TABLE trips ALTER COLUMN total_cost TYPE numeric(28,2);
