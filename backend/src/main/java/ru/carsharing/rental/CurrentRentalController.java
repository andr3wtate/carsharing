package ru.carsharing.rental;

import java.security.Principal;
import java.time.OffsetDateTime;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.carsharing.api.ApiException;

@RestController
class CurrentRentalController {

    private final CurrentRentalRepository rentals;

    CurrentRentalController(CurrentRentalRepository rentals) {
        this.rentals = rentals;
    }

    @GetMapping("/api/me/current-rental")
    CurrentRental read(Principal principal) {
        var snapshot = rentals.find(principal.getName())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Войдите в систему"));
        if (snapshot.tripId() != null) {
            return new CurrentTrip(Kind.TRIP, snapshot.tripId(), snapshot.tripCarId(), snapshot.serverTime());
        }
        if (snapshot.bookingId() != null) {
            return new CurrentBooking(Kind.BOOKING, snapshot.bookingId(), snapshot.bookingCarId(),
                    snapshot.expiresAt(), snapshot.serverTime());
        }
        return new NoRental(Kind.NONE, snapshot.serverTime());
    }

    enum Kind {
        BOOKING, TRIP, NONE
    }

    sealed interface CurrentRental permits CurrentTrip, CurrentBooking, NoRental {
    }

    record CurrentTrip(Kind type, long tripId, long carId, OffsetDateTime serverTime) implements CurrentRental {
    }

    record CurrentBooking(Kind type, long bookingId, long carId, OffsetDateTime expiresAt,
                          OffsetDateTime serverTime) implements CurrentRental {
    }

    record NoRental(Kind type, OffsetDateTime serverTime) implements CurrentRental {
    }
}
