package ru.carsharing.trips;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.carsharing.api.ApiException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TripPricingTest {

    private static final OffsetDateTime START = OffsetDateTime.parse("2026-01-01T00:00:00Z");
    private static final BigDecimal RATE = new BigDecimal("12.00");

    @ParameterizedTest
    @CsvSource({"0,0,12.00", "59,999999000,12.00", "60,0,12.00", "60,1000,24.00", "620,0,132.00"})
    void chargesFullMinutesAndPreservesFractionalDuration(long seconds, int nanos, String expected) {
        var quote = TripPricing.quote(START, START.plusSeconds(seconds).plusNanos(nanos), RATE);
        assertThat(quote.durationSeconds()).isEqualByComparingTo(
                BigDecimal.valueOf(seconds).add(BigDecimal.valueOf(nanos, 9)));
        assertThat(quote.cost()).isEqualByComparingTo(expected);
    }

    @Test
    void rejectsAnEndBeforeStart() {
        assertThatThrownBy(() -> TripPricing.quote(START, START.minusNanos(1), RATE)).isInstanceOf(ApiException.class);
    }
}
