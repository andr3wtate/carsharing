package ru.carsharing.trips;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;

import org.springframework.http.HttpStatus;
import ru.carsharing.api.ApiException;

final class TripPricing {

    private static final BigDecimal SECONDS_PER_MINUTE = BigDecimal.valueOf(60);

    private TripPricing() {
    }

    static Quote quote(OffsetDateTime startedAt, OffsetDateTime end, BigDecimal rate) {
        BigDecimal seconds = elapsedSeconds(startedAt, end);
        BigDecimal minutes = seconds.divide(SECONDS_PER_MINUTE, 0, RoundingMode.CEILING).max(BigDecimal.ONE);
        return new Quote(seconds, rate.multiply(minutes));
    }

    static BigDecimal elapsedSeconds(OffsetDateTime startedAt, OffsetDateTime end) {
        Duration elapsed = Duration.between(startedAt, end);
        if (elapsed.isNegative()) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INVALID_TRIP_TIME",
                    "Не удалось рассчитать продолжительность поездки");
        }
        return BigDecimal.valueOf(elapsed.getSeconds()).add(BigDecimal.valueOf(elapsed.getNano(), 9));
    }

    record Quote(BigDecimal durationSeconds, BigDecimal cost) {
    }
}
