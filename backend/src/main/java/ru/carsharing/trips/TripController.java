package ru.carsharing.trips;

import java.math.BigDecimal;
import java.security.Principal;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import ru.carsharing.api.StrictBooleanDeserializer;
import ru.carsharing.photos.PhotoUpload.UploadedPhoto;
import tools.jackson.databind.annotation.JsonDeserialize;

@RestController
@RequestMapping("/api/trips")
class TripController {

    private final TripService trips;

    TripController(TripService trips) {
        this.trips = trips;
    }

    @GetMapping
    List<TripService.CompletedTrip> history(
            @RequestParam(name = "status", defaultValue = "COMPLETED") @Pattern(regexp = "COMPLETED") String status,
            @RequestParam(name = "page", defaultValue = "0") @Min(0) int page,
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) int size,
            Principal principal) {
        return trips.history(principal.getName(), page, size);
    }

    @GetMapping("/{tripId}")
    TripService.TripDetails read(@PathVariable("tripId") @Positive long tripId, Principal principal) {
        return trips.read(principal.getName(), tripId);
    }

    @PutMapping(path = "/{tripId}/lock", consumes = MediaType.APPLICATION_JSON_VALUE)
    LockState changeLock(@PathVariable("tripId") @Positive long tripId, @Valid @RequestBody LockState request,
                         Principal principal) {
        return new LockState(trips.changeLock(principal.getName(), tripId, request.locked()));
    }

    @PutMapping(path = "/{tripId}/location", consumes = MediaType.APPLICATION_JSON_VALUE)
    TripRepository.Location changeLocation(@PathVariable("tripId") @Positive long tripId,
                                           @Valid @RequestBody LocationRequest request, Principal principal) {
        return trips.changeLocation(principal.getName(), tripId, request.latitude(), request.longitude());
    }

    @PostMapping(path = "/{tripId}/photos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    List<UploadedPhoto> uploadAfter(@PathVariable("tripId") @Positive long tripId, MultipartHttpServletRequest request,
                                    Principal principal) {
        return trips.uploadAfter(principal.getName(), tripId, () -> request.getFiles("files"));
    }

    @PostMapping("/{tripId}/complete")
    TripRepository.Completion complete(@PathVariable("tripId") @Positive long tripId, Principal principal) {
        return trips.complete(principal.getName(), tripId);
    }

    @GetMapping("/{tripId}/photos")
    List<TripRepository.TripPhoto> listPhotos(@PathVariable("tripId") @Positive long tripId, Principal principal) {
        return trips.listPhotos(principal.getName(), tripId);
    }

    record LockState(@NotNull @JsonDeserialize(using = StrictBooleanDeserializer.class) Boolean locked) {
    }

    record LocationRequest(@NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal latitude,
                           @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal longitude) {
    }
}
