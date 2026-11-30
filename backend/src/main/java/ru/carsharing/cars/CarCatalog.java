package ru.carsharing.cars;

import java.math.BigDecimal;
import java.sql.Types;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class CarCatalog {

    private static final String CATALOG = """
            WITH catalog AS (
                SELECT c.id, c.brand, c.model, c.car_number, c.fuel_level,
                       c.price_per_minute, c.latitude, c.longitude,
                       CASE
                           WHEN NOT c.is_serviceable THEN 'UNAVAILABLE'
                           WHEN EXISTS (
                               SELECT 1 FROM bookings b JOIN trips t ON t.booking_id = b.id
                               WHERE b.car_id = c.id AND t.finished_at IS NULL
                           ) THEN 'RENTED'
                           WHEN EXISTS (
                               SELECT 1 FROM bookings b WHERE b.car_id = c.id AND b.status = 'ACTIVE'
                           ) THEN 'RESERVED'
                           ELSE 'AVAILABLE'
                       END AS availability
                FROM cars c
            )
            """;

    private final JdbcClient jdbc;

    CarCatalog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<CarSummary> available(String brand, String model, BigDecimal maxPricePerMinute) {
        return jdbc.sql(CATALOG + """
                SELECT * FROM catalog
                WHERE availability = 'AVAILABLE'
                    AND (:brand IS NULL OR lower(brand) = lower(:brand))
                    AND (:model IS NULL OR lower(model) = lower(:model))
                    AND (:maxPrice IS NULL OR price_per_minute <= :maxPrice)
                ORDER BY id
                """)
                .param("brand", brand, Types.VARCHAR)
                .param("model", model, Types.VARCHAR)
                .param("maxPrice", maxPricePerMinute, Types.NUMERIC)
                .query(CarSummary.class)
                .list();
    }

    Optional<CarDetails> details(long carId) {
        return jdbc.sql(CATALOG + "SELECT * FROM catalog WHERE id = :id")
                .param("id", carId)
                .query(CarDetails.class)
                .optional();
    }

    record CarSummary(long id, String brand, String model, String carNumber, int fuelLevel,
                      BigDecimal pricePerMinute, BigDecimal latitude, BigDecimal longitude) {
    }

    record CarDetails(long id, String brand, String model, String carNumber, int fuelLevel,
                      BigDecimal pricePerMinute, BigDecimal latitude, BigDecimal longitude,
                      Availability availability) {
    }

    enum Availability {
        AVAILABLE, RESERVED, RENTED, UNAVAILABLE
    }
}
