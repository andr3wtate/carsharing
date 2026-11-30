package ru.carsharing.trips;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class TripRepository {

    private static final String DETAILS = """
            SELECT t.id, t.booking_id, b.user_id, b.car_id, t.started_at, t.finished_at, t.price_per_minute,
                   t.total_cost, t.end_latitude, t.end_longitude,
                   c.brand, c.model, c.car_number, c.is_locked, c.latitude, c.longitude,
                   statement_timestamp() AS server_time
            FROM trips t JOIN bookings b ON b.id = t.booking_id JOIN cars c ON c.id = b.car_id
            """;

    private final JdbcClient jdbc;

    TripRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Trip> find(long tripId) {
        return jdbc.sql(DETAILS + "WHERE t.id = :id").param("id", tripId).query(Trip.class).optional();
    }

    List<Trip> history(long userId, int limit, long offset) {
        return jdbc.sql(DETAILS + """
                WHERE b.user_id = :userId AND t.finished_at IS NOT NULL
                ORDER BY t.started_at DESC, t.id DESC LIMIT :limit OFFSET :offset
                """).param("userId", userId).param("limit", limit).param("offset", offset).query(Trip.class).list();
    }

    Location setLocation(long carId, BigDecimal latitude, BigDecimal longitude) {
        return jdbc.sql("""
                UPDATE cars SET latitude = :latitude, longitude = :longitude
                WHERE id = :carId RETURNING latitude, longitude
                """).param("carId", carId).param("latitude", latitude).param("longitude", longitude)
                .query(Location.class).single();
    }

    boolean hasAfterPhoto(long tripId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM photos WHERE trip_id = :id AND kind = 'AFTER')")
                .param("id", tripId).query(Boolean.class).single();
    }

    Completion finish(Trip trip, OffsetDateTime finishedAt, BigDecimal totalCost) {
        return jdbc.sql("""
                UPDATE trips SET finished_at = :finishedAt, total_cost = :totalCost,
                    end_latitude = :latitude, end_longitude = :longitude
                WHERE id = :id AND finished_at IS NULL
                RETURNING id AS trip_id, finished_at, total_cost
                """).param("id", trip.id()).param("finishedAt", finishedAt).param("totalCost", totalCost)
                .param("latitude", trip.latitude()).param("longitude", trip.longitude()).query(Completion.class).single();
    }

    List<TripPhoto> photos(long bookingId, long tripId) {
        return jdbc.sql("""
                SELECT id AS photo_id, kind, uploaded_at FROM photos
                WHERE (kind = 'BEFORE' AND booking_id = :bookingId) OR (kind = 'AFTER' AND trip_id = :tripId)
                ORDER BY CASE WHEN kind = 'BEFORE' THEN 0 ELSE 1 END, uploaded_at, id
                """).param("bookingId", bookingId).param("tripId", tripId).query(TripPhoto.class).list();
    }

    record Trip(long id, long bookingId, long userId, long carId, OffsetDateTime startedAt, OffsetDateTime finishedAt,
                BigDecimal pricePerMinute, BigDecimal totalCost, BigDecimal endLatitude, BigDecimal endLongitude,
                String brand, String model, String carNumber, boolean isLocked, BigDecimal latitude,
                BigDecimal longitude, OffsetDateTime serverTime) {
    }

    record Completion(long tripId, OffsetDateTime finishedAt, BigDecimal totalCost) {
    }

    record TripPhoto(long photoId, String kind, OffsetDateTime uploadedAt) {
    }

    record Location(BigDecimal latitude, BigDecimal longitude) {
    }
}
