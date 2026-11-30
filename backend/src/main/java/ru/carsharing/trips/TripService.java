package ru.carsharing.trips;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import ru.carsharing.api.ApiException;
import ru.carsharing.notifications.RentalNotifications;
import ru.carsharing.photos.PhotoUpload;
import ru.carsharing.photos.PhotoUpload.UploadedPhoto;
import ru.carsharing.rental.RentalResources;
import ru.carsharing.rental.RentalResources.CarState;
import ru.carsharing.trips.TripRepository.Completion;
import ru.carsharing.trips.TripRepository.Location;
import ru.carsharing.trips.TripRepository.Trip;
import ru.carsharing.trips.TripRepository.TripPhoto;

@Service
class TripService {

    private static final Logger LOG = LoggerFactory.getLogger(TripService.class);

    private final TripRepository trips;
    private final RentalResources resources;
    private final PhotoUpload photos;
    private final CompletionZone zone;
    private final RentalNotifications notifications;

    TripService(TripRepository trips, RentalResources resources, PhotoUpload photos, CompletionZone zone,
                RentalNotifications notifications) {
        this.trips = trips;
        this.resources = resources;
        this.photos = photos;
        this.zone = zone;
        this.notifications = notifications;
    }

    TripDetails read(String email, long tripId) {
        Trip trip = ownedTrip(tripId, userId(email));
        if (trip.finishedAt() != null) {
            return completedDetails(trip);
        }
        var quote = TripPricing.quote(trip.startedAt(), trip.serverTime(), trip.pricePerMinute());
        var car = new Car(trip.carId(), trip.brand(), trip.model(), trip.carNumber(), trip.latitude(), trip.longitude());
        return new ActiveTrip(trip.id(), car, trip.startedAt(), quote.durationSeconds(), trip.pricePerMinute(),
                quote.cost(), trip.isLocked());
    }

    List<CompletedTrip> history(String email, int page, int size) {
        return trips.history(userId(email), size, (long) page * size).stream().map(TripService::completedDetails).toList();
    }

    List<TripPhoto> listPhotos(String email, long tripId) {
        Trip trip = ownedTrip(tripId, userId(email));
        return trips.photos(trip.bookingId(), trip.id());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Completion complete(String email, long tripId) {
        LockedTrip locked = lockOwnedTrip(email, tripId);
        Trip trip = locked.trip();
        if (trip.finishedAt() != null) {
            return new Completion(trip.id(), trip.finishedAt(), trip.totalCost());
        }
        if (!zone.contains(trip.latitude(), trip.longitude())) {
            throw new ApiException(HttpStatus.CONFLICT, "OUTSIDE_COMPLETION_ZONE", "Автомобиль находится вне зоны завершения");
        }
        if (!trips.hasAfterPhoto(tripId)) {
            throw new ApiException(HttpStatus.CONFLICT, "AFTER_PHOTO_REQUIRED", "Добавьте фотографию после поездки");
        }
        if (!trip.isLocked()) {
            closeCar(trip.carId());
        }

        OffsetDateTime finishedAt = resources.currentTime();
        var quote = TripPricing.quote(trip.startedAt(), finishedAt, trip.pricePerMinute());
        Completion completion = trips.finish(trip, finishedAt, quote.cost());
        notifications.carReleased(trip.carId(), locked.car().isServiceable());
        return completion;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean changeLock(String email, long tripId, boolean locked) {
        LockedTrip trip = lockActiveTrip(email, tripId);
        if (!trip.car().isServiceable()) {
            throw new ApiException(HttpStatus.CONFLICT, "CAR_UNAVAILABLE", "Автомобиль технически недоступен");
        }
        resources.setLocked(trip.trip().carId(), locked);
        return locked;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Location changeLocation(String email, long tripId, BigDecimal latitude, BigDecimal longitude) {
        LockedTrip trip = lockActiveTrip(email, tripId);
        return trips.setLocation(trip.trip().carId(), latitude, longitude);
    }

    List<UploadedPhoto> uploadAfter(String email, long tripId, Supplier<List<MultipartFile>> files) {
        requireActive(ownedTrip(tripId, userId(email)));
        return photos.after(tripId, files, () -> {
            lockActiveTrip(email, tripId);
            return resources.currentTime();
        });
    }

    private LockedTrip lockActiveTrip(String email, long tripId) {
        LockedTrip trip = lockOwnedTrip(email, tripId);
        requireActive(trip.trip());
        return trip;
    }

    private LockedTrip lockOwnedTrip(String email, long tripId) {
        long userId = resources.lockUser(email).orElseThrow(TripService::noUser);
        Trip trip = ownedTrip(tripId, userId);
        CarState car = resources.lockCar(trip.carId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CAR_NOT_FOUND", "Автомобиль не найден"));
        return new LockedTrip(ownedTrip(tripId, userId), car);
    }

    private Trip ownedTrip(long tripId, long userId) {
        Trip trip = trips.find(tripId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRIP_NOT_FOUND", "Поездка не найдена"));
        if (trip.userId() != userId) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Поездка принадлежит другому пользователю");
        }
        return trip;
    }

    private static void requireActive(Trip trip) {
        if (trip.finishedAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "TRIP_NOT_ACTIVE", "Поездка уже завершена");
        }
    }

    private long userId(String email) {
        return resources.findUser(email).orElseThrow(TripService::noUser);
    }

    private void closeCar(long carId) {
        try {
            if (resources.setLocked(carId, true) == 1) {
                return;
            }
            LOG.warn("Closing the car {} did not update its lock state", carId);
        } catch (DataAccessException failure) {
            LOG.error("Could not close car {} while completing the trip", carId, failure);
        }
        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CAR_LOCK_FAILED", "Не удалось закрыть автомобиль");
    }

    private static CompletedTrip completedDetails(Trip trip) {
        var car = new CarSummary(trip.carId(), trip.brand(), trip.model(), trip.carNumber());
        var duration = TripPricing.elapsedSeconds(trip.startedAt(), trip.finishedAt());
        return new CompletedTrip(trip.id(), car, trip.startedAt(), trip.finishedAt(), duration,
                trip.pricePerMinute(), trip.totalCost(), trip.endLatitude(), trip.endLongitude());
    }

    private static ApiException noUser() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Войдите в систему");
    }

    private record LockedTrip(Trip trip, CarState car) {
    }

    sealed interface TripDetails permits ActiveTrip, CompletedTrip {
    }

    record ActiveTrip(long tripId, Car car, OffsetDateTime startedAt, BigDecimal durationSeconds,
                      BigDecimal pricePerMinute, BigDecimal currentCost, boolean locked) implements TripDetails {
    }

    record CompletedTrip(long tripId, CarSummary car, OffsetDateTime startedAt, OffsetDateTime finishedAt,
                         BigDecimal durationSeconds, BigDecimal pricePerMinute, BigDecimal totalCost,
                         BigDecimal endLatitude, BigDecimal endLongitude) implements TripDetails {
    }

    record Car(long id, String brand, String model, String carNumber, BigDecimal latitude, BigDecimal longitude) {
    }

    record CarSummary(long id, String brand, String model, String carNumber) {
    }
}
