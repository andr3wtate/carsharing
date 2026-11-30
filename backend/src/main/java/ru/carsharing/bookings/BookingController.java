package ru.carsharing.bookings;

import java.security.Principal;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertFalse;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import ru.carsharing.api.StrictBooleanDeserializer;
import ru.carsharing.photos.PhotoUpload.UploadedPhoto;
import tools.jackson.databind.annotation.JsonDeserialize;

@RestController
@RequestMapping("/api/bookings")
class BookingController {

    private final BookingService bookings;

    BookingController(BookingService bookings) {
        this.bookings = bookings;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<BookingService.Receipt> create(@Valid @RequestBody CreateRequest request, Principal principal) {
        BookingService.CreateResult result = bookings.create(principal.getName(), request.carId());
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.receipt());
    }

    @GetMapping("/{bookingId}")
    BookingService.View read(@PathVariable("bookingId") @Positive long bookingId, Principal principal) {
        return bookings.read(principal.getName(), bookingId);
    }

    @PostMapping("/{bookingId}/cancel")
    CancelResponse cancel(@PathVariable("bookingId") @Positive long bookingId, Principal principal) {
        return new CancelResponse(bookings.cancel(principal.getName(), bookingId));
    }

    @PutMapping(path = "/{bookingId}/lock", consumes = MediaType.APPLICATION_JSON_VALUE)
    LockResponse open(@PathVariable("bookingId") @Positive long bookingId, @Valid @RequestBody OpenRequest request,
                      Principal principal) {
        bookings.open(principal.getName(), bookingId);
        return new LockResponse(false);
    }

    @PostMapping(path = "/{bookingId}/photos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    List<UploadedPhoto> uploadBefore(@PathVariable("bookingId") @Positive long bookingId,
                                     MultipartHttpServletRequest request, Principal principal) {
        return bookings.uploadBefore(principal.getName(), bookingId, () -> request.getFiles("files"));
    }

    record CreateRequest(@NotNull @Positive Long carId) {
    }

    record CancelResponse(Booking.Status status) {
    }

    record OpenRequest(@NotNull @AssertFalse @JsonDeserialize(using = StrictBooleanDeserializer.class) Boolean locked) {
    }

    record LockResponse(boolean locked) {
    }
}
