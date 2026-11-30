package ru.carsharing.trips;

import java.math.BigDecimal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class CompletionZone {

    private final BigDecimal minLatitude;
    private final BigDecimal maxLatitude;
    private final BigDecimal minLongitude;
    private final BigDecimal maxLongitude;

    CompletionZone(@Value("${carsharing.completion-zone.min-latitude}") BigDecimal minLatitude,
                   @Value("${carsharing.completion-zone.max-latitude}") BigDecimal maxLatitude,
                   @Value("${carsharing.completion-zone.min-longitude}") BigDecimal minLongitude,
                   @Value("${carsharing.completion-zone.max-longitude}") BigDecimal maxLongitude) {
        validateBounds(minLatitude, maxLatitude, 90, "latitude");
        validateBounds(minLongitude, maxLongitude, 180, "longitude");
        this.minLatitude = minLatitude;
        this.maxLatitude = maxLatitude;
        this.minLongitude = minLongitude;
        this.maxLongitude = maxLongitude;
    }

    boolean contains(BigDecimal latitude, BigDecimal longitude) {
        return inRange(latitude, minLatitude, maxLatitude) && inRange(longitude, minLongitude, maxLongitude);
    }

    private static boolean inRange(BigDecimal value, BigDecimal min, BigDecimal max) {
        return value.compareTo(min) >= 0 && value.compareTo(max) <= 0;
    }

    private static void validateBounds(BigDecimal min, BigDecimal max, int limit, String axis) {
        if (min.compareTo(max) > 0 || min.compareTo(BigDecimal.valueOf(-limit)) < 0
                || max.compareTo(BigDecimal.valueOf(limit)) > 0) {
            throw new IllegalArgumentException("Invalid completion zone " + axis + " bounds");
        }
    }
}
