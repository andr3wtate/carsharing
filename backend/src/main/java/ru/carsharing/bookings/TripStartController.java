package ru.carsharing.bookings;

import java.security.Principal;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/trips")
class TripStartController {

    private final BookingService bookings;

    TripStartController(BookingService bookings) {
        this.bookings = bookings;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    BookingRepository.StartedTrip start(@Valid @RequestBody StartRequest request, Principal principal) {
        return bookings.startTrip(principal.getName(), request.bookingId());
    }

    record StartRequest(@NotNull @Positive Long bookingId) {
    }
}
