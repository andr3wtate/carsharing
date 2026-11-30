package ru.carsharing.rental;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class RentalResources {

    private static final String USER_ID = "SELECT id FROM users WHERE email = :email";
    private static final String CAR_STATE = "SELECT is_serviceable, is_locked, price_per_minute FROM cars WHERE id = :id";

    private final JdbcClient jdbc;

    RentalResources(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Long> findUser(String email) {
        return jdbc.sql(USER_ID).param("email", email).query(Long.class).optional();
    }

    public Optional<Long> lockUser(String email) {
        return jdbc.sql(USER_ID + " FOR UPDATE").param("email", email).query(Long.class).optional();
    }

    public String lockUser(long id) {
        return jdbc.sql("SELECT email FROM users WHERE id = :id FOR UPDATE")
                .param("id", id).query(String.class).single();
    }

    public Optional<CarState> findCar(long id) {
        return jdbc.sql(CAR_STATE).param("id", id).query(CarState.class).optional();
    }

    public Optional<CarState> lockCar(long id) {
        return jdbc.sql(CAR_STATE + " FOR UPDATE").param("id", id).query(CarState.class).optional();
    }

    public int setLocked(long carId, boolean locked) {
        return jdbc.sql("UPDATE cars SET is_locked = :locked WHERE id = :id AND is_locked <> :locked")
                .param("id", carId).param("locked", locked).update();
    }

    public OffsetDateTime currentTime() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    public record CarState(boolean isServiceable, boolean isLocked, BigDecimal pricePerMinute) {
    }
}
