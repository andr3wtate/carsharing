CREATE TABLE users (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name varchar(50) NOT NULL,
    email text NOT NULL,
    password_hash text NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uq_users_email UNIQUE (email)
);

CREATE TABLE cars (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    brand text NOT NULL,
    model text NOT NULL,
    car_number text NOT NULL,
    fuel_level smallint NOT NULL,
    latitude numeric(9,6) NOT NULL,
    longitude numeric(9,6) NOT NULL,
    price_per_minute numeric(10,2) NOT NULL,
    is_serviceable boolean NOT NULL,
    is_locked boolean NOT NULL,
    CONSTRAINT uq_cars_car_number UNIQUE (car_number),
    CONSTRAINT ck_cars_fuel_level CHECK (fuel_level BETWEEN 0 AND 100),
    CONSTRAINT ck_cars_latitude CHECK (latitude BETWEEN -90 AND 90),
    CONSTRAINT ck_cars_longitude CHECK (longitude BETWEEN -180 AND 180),
    CONSTRAINT ck_cars_price CHECK (price_per_minute > 0 AND price_per_minute <> 'NaN'::numeric)
);

CREATE TABLE bookings (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users (id),
    car_id bigint NOT NULL REFERENCES cars (id),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    status text NOT NULL,
    CONSTRAINT ck_bookings_status CHECK (status IN ('ACTIVE', 'CANCELLED', 'EXPIRED', 'COMPLETED')),
    CONSTRAINT ck_bookings_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_bookings_user_id ON bookings (user_id);
CREATE INDEX idx_bookings_car_id ON bookings (car_id);
CREATE INDEX idx_bookings_active_expires_at ON bookings (expires_at) WHERE status = 'ACTIVE';
CREATE UNIQUE INDEX uq_bookings_active_user ON bookings (user_id) WHERE status = 'ACTIVE';
CREATE UNIQUE INDEX uq_bookings_active_car ON bookings (car_id) WHERE status = 'ACTIVE';

CREATE TABLE trips (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    booking_id bigint NOT NULL REFERENCES bookings (id),
    started_at timestamptz NOT NULL,
    price_per_minute numeric(10,2) NOT NULL,
    finished_at timestamptz,
    total_cost numeric(12,2),
    end_latitude numeric(9,6),
    end_longitude numeric(9,6),
    CONSTRAINT uq_trips_booking_id UNIQUE (booking_id),
    CONSTRAINT ck_trips_price CHECK (price_per_minute > 0 AND price_per_minute <> 'NaN'::numeric),
    CONSTRAINT ck_trips_total_cost CHECK (total_cost > 0 AND total_cost <> 'NaN'::numeric),
    CONSTRAINT ck_trips_end_latitude CHECK (end_latitude BETWEEN -90 AND 90),
    CONSTRAINT ck_trips_end_longitude CHECK (end_longitude BETWEEN -180 AND 180),
    CONSTRAINT ck_trips_chronology CHECK (finished_at >= started_at),
    CONSTRAINT ck_trips_completion CHECK (
        (finished_at IS NULL AND total_cost IS NULL AND end_latitude IS NULL AND end_longitude IS NULL)
        OR (finished_at IS NOT NULL AND total_cost IS NOT NULL AND end_latitude IS NOT NULL AND end_longitude IS NOT NULL)
    )
);

CREATE TABLE photos (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    booking_id bigint REFERENCES bookings (id),
    trip_id bigint REFERENCES trips (id),
    kind text NOT NULL,
    storage_key text NOT NULL,
    uploaded_at timestamptz NOT NULL,
    CONSTRAINT uq_photos_storage_key UNIQUE (storage_key),
    CONSTRAINT ck_photos_kind_link CHECK (
        (kind = 'BEFORE' AND booking_id IS NOT NULL AND trip_id IS NULL)
        OR (kind = 'AFTER' AND booking_id IS NULL AND trip_id IS NOT NULL)
    )
);
