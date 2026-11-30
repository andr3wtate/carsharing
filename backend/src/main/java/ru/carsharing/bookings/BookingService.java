package ru.carsharing.bookings;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import ru.carsharing.api.ApiException;
import ru.carsharing.bookings.Booking.Status;
import ru.carsharing.bookings.BookingRepository.StartedTrip;
import ru.carsharing.notifications.RentalNotifications;
import ru.carsharing.photos.PhotoUpload;
import ru.carsharing.photos.PhotoUpload.UploadedPhoto;
import ru.carsharing.rental.RentalResources;
import ru.carsharing.rental.RentalResources.CarState;

@Service
class BookingService {

    private static final int MAX_CREATE_ATTEMPTS = 3;

    private final BookingRepository repository;
    private final RentalResources resources;
    private final PhotoUpload photos;
    private final RentalNotifications notifications;
    private final TransactionTemplate transaction;
    private final Duration duration;

    BookingService(BookingRepository repository, RentalResources resources, PhotoUpload photos,
                   RentalNotifications notifications, PlatformTransactionManager manager,
                   @Value("${carsharing.booking.duration}") Duration duration) {
        if (duration.compareTo(Duration.ofNanos(1_000)) < 0) {
            throw new IllegalArgumentException("Booking duration must be at least one microsecond");
        }
        this.repository = repository;
        this.resources = resources;
        this.photos = photos;
        this.notifications = notifications;
        this.duration = duration;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    CreateResult create(String email, long carId) {
        try {
            for (int attempt = 0; attempt < MAX_CREATE_ATTEMPTS; attempt++) {
                switch (transaction.execute(ignored -> attemptCreate(email, carId))) {
                    case CreateResult result -> { return result; }
                    case ExpiredBookings expired -> expired.ids().forEach(this::expire);
                }
            }
        } catch (DuplicateKeyException exception) {
            throw conflict("BOOKING_CONFLICT", "Пользователь или автомобиль уже занят");
        }
        throw conflict("BOOKING_CONFLICT", "Состояние бронирования изменилось, повторите запрос");
    }

    View read(String email, long bookingId) {
        long userId = resources.findUser(email).orElseThrow(BookingService::noUser);
        Booking booking = ownedBooking(bookingId, userId);
        OffsetDateTime now = resources.currentTime();
        Status status = booking.isDueAt(now) ? Status.EXPIRED : booking.status();
        return new View(status, booking.expiresAt(), now);
    }

    Status cancel(String email, long bookingId) {
        return transaction.execute(ignored -> {
            Preparation preparation = lockOwnedBooking(email, bookingId);
            Booking booking = preparation.booking();
            return switch (booking.status()) {
                case COMPLETED -> throw conflict("BOOKING_COMPLETED", "По брони уже началась поездка");
                case CANCELLED, EXPIRED -> booking.status();
                case ACTIVE -> {
                    Status status = booking.isDueAt(resources.currentTime()) ? Status.EXPIRED : Status.CANCELLED;
                    release(booking, status, preparation.car(), email);
                    yield status;
                }
            };
        });
    }

    void open(String email, long bookingId) {
        transaction.executeWithoutResult(ignored -> {
            var preparation = lockOwnedBooking(email, bookingId);
            requireServiceable(preparation.car());
            requireActive(preparation.booking(), resources.currentTime());
            resources.setLocked(preparation.booking().carId(), false);
        });
    }

    List<UploadedPhoto> uploadBefore(String email, long bookingId, Supplier<List<MultipartFile>> files) {
        long userId = resources.findUser(email).orElseThrow(BookingService::noUser);
        Booking booking = ownedBooking(bookingId, userId);
        requireActive(booking, resources.currentTime());
        requireOpen(resources.findCar(booking.carId()).orElseThrow(BookingService::noCar));
        return photos.before(bookingId, files, () -> {
            var preparation = lockOwnedBooking(email, bookingId);
            OffsetDateTime now = resources.currentTime();
            requireActive(preparation.booking(), now);
            requireOpen(preparation.car());
            return now;
        });
    }

    StartedTrip startTrip(String email, long bookingId) {
        try {
            return transaction.execute(ignored -> {
                var preparation = lockOwnedBooking(email, bookingId);
                Booking booking = preparation.booking();
                requireActive(booking, resources.currentTime());
                requireOpen(preparation.car());
                if (!repository.hasBeforePhoto(bookingId)) {
                    throw conflict("BEFORE_PHOTO_REQUIRED", "Добавьте фотографию перед поездкой");
                }
                if (repository.hasActiveTrip(booking.userId(), booking.carId())) {
                    throw conflict("ACTIVE_TRIP", "У пользователя или автомобиля есть активная поездка");
                }
                OffsetDateTime startedAt = resources.currentTime();
                requireActive(booking, startedAt);
                repository.setStatus(bookingId, Status.COMPLETED);
                StartedTrip trip = repository.insertTrip(bookingId, startedAt, preparation.car().pricePerMinute());
                notifications.carRented(booking.carId());
                return trip;
            });
        } catch (DuplicateKeyException failure) {
            throw conflict("BOOKING_COMPLETED", "По брони уже началась поездка");
        }
    }

    void expire(long bookingId) {
        transaction.executeWithoutResult(ignored -> {
            Booking candidate = repository.find(bookingId).orElse(null);
            if (candidate == null || candidate.status() != Status.ACTIVE) {
                return;
            }
            String email = resources.lockUser(candidate.userId());
            CarState car = lockCar(candidate.carId());
            Booking booking = repository.find(bookingId).orElseThrow(BookingService::noBooking);
            if (booking.isDueAt(resources.currentTime())) {
                release(booking, Status.EXPIRED, car, email);
            }
        });
    }

    private CreateAttempt attemptCreate(String email, long carId) {
        long userId = resources.lockUser(email).orElseThrow(BookingService::noUser);
        requireServiceable(lockCar(carId));
        if (repository.hasActiveTrip(userId, carId)) {
            throw conflict("ACTIVE_TRIP", "У пользователя или автомобиля есть активная поездка");
        }

        List<Booking> active = repository.activeBookings(userId, carId);
        OffsetDateTime now = resources.currentTime();
        List<Long> stale = new ArrayList<>();
        for (Booking booking : active) {
            if (booking.isDueAt(now)) {
                stale.add(booking.id());
            } else if (booking.userId() == userId && booking.carId() == carId) {
                return new CreateResult(new Receipt(booking.id(), booking.expiresAt(), now), false);
            } else if (booking.userId() == userId) {
                throw conflict("USER_ALREADY_BOOKED", "У вас уже есть действующая бронь");
            } else {
                throw conflict("CAR_ALREADY_BOOKED", "Автомобиль уже забронирован");
            }
        }
        if (!stale.isEmpty()) {
            return new ExpiredBookings(stale);
        }

        Booking booking = repository.insert(userId, carId, now, now.plus(duration));
        notifications.carReserved(carId);
        return new CreateResult(new Receipt(booking.id(), booking.expiresAt(), now), true);
    }

    private Booking ownedBooking(long bookingId, long userId) {
        Booking booking = repository.find(bookingId).orElseThrow(BookingService::noBooking);
        if (booking.userId() != userId) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Бронь принадлежит другому пользователю");
        }
        return booking;
    }

    private Preparation lockOwnedBooking(String email, long bookingId) {
        long userId = resources.lockUser(email).orElseThrow(BookingService::noUser);
        Booking booking = ownedBooking(bookingId, userId);
        CarState car = lockCar(booking.carId());
        return new Preparation(ownedBooking(bookingId, userId), car);
    }

    private CarState lockCar(long carId) {
        return resources.lockCar(carId).orElseThrow(BookingService::noCar);
    }

    private void release(Booking booking, Status status, CarState car, String owner) {
        resources.setLocked(booking.carId(), true);
        repository.setStatus(booking.id(), status);
        notifications.carReleased(booking.carId(), car.isServiceable());
        if (status == Status.EXPIRED) {
            notifications.bookingExpired(owner, booking.id(), booking.expiresAt());
        }
    }

    private static void requireActive(Booking booking, OffsetDateTime now) {
        if (booking.status() == Status.EXPIRED || booking.isDueAt(now)) {
            throw conflict("BOOKING_EXPIRED", "Срок бронирования истёк");
        }
        if (booking.status() == Status.COMPLETED) {
            throw conflict("BOOKING_COMPLETED", "По брони уже началась поездка");
        }
        if (booking.status() != Status.ACTIVE) {
            throw conflict("BOOKING_NOT_ACTIVE", "Бронь больше не действует");
        }
    }

    private static void requireOpen(CarState car) {
        requireServiceable(car);
        if (car.isLocked()) {
            throw conflict("CAR_LOCKED", "Сначала откройте автомобиль");
        }
    }

    private static void requireServiceable(CarState car) {
        if (!car.isServiceable()) {
            throw conflict("CAR_UNAVAILABLE", "Автомобиль технически недоступен");
        }
    }

    private static ApiException noCar() {
        return new ApiException(HttpStatus.NOT_FOUND, "CAR_NOT_FOUND", "Автомобиль не найден");
    }

    private static ApiException noBooking() {
        return new ApiException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND", "Бронь не найдена");
    }

    private static ApiException noUser() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Войдите в систему");
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    private sealed interface CreateAttempt permits CreateResult, ExpiredBookings {
    }

    private record ExpiredBookings(List<Long> ids) implements CreateAttempt {
    }

    private record Preparation(Booking booking, CarState car) {
    }

    record CreateResult(Receipt receipt, boolean created) implements CreateAttempt {
    }

    record Receipt(long bookingId, OffsetDateTime expiresAt, OffsetDateTime serverTime) {
    }

    record View(Status status, OffsetDateTime expiresAt, OffsetDateTime serverTime) {
    }

}
