package ru.carsharing.notifications;

import java.time.OffsetDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class RentalNotifications {

    private static final Logger LOG = LoggerFactory.getLogger(RentalNotifications.class);

    private final ApplicationEventPublisher events;
    private final SimpMessagingTemplate messages;

    RentalNotifications(ApplicationEventPublisher events, SimpMessagingTemplate messages) {
        this.events = events;
        this.messages = messages;
    }

    public void carReserved(long carId) {
        events.publishEvent(new CarEvent(carId, Availability.RESERVED));
    }

    public void carRented(long carId) {
        events.publishEvent(new CarEvent(carId, Availability.RENTED));
    }

    public void carReleased(long carId, boolean serviceable) {
        events.publishEvent(new CarEvent(carId, serviceable ? Availability.AVAILABLE : Availability.UNAVAILABLE));
    }

    public void bookingExpired(String owner, long bookingId, OffsetDateTime expiredAt) {
        events.publishEvent(new ExpiryEvent(owner, new BookingExpiry(bookingId, expiredAt)));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void sendAvailability(CarEvent event) {
        try {
            messages.convertAndSend(StompConfiguration.CARS_TOPIC, new Envelope<>("car.availability.changed", event));
        } catch (RuntimeException failure) {
            LOG.warn("Could not notify about availability of car {}", event.carId(), failure);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void sendExpiry(ExpiryEvent event) {
        try {
            messages.convertAndSendToUser(event.owner(), StompConfiguration.BOOKING_QUEUE,
                    new Envelope<>("booking.expired", event.payload()));
        } catch (RuntimeException failure) {
            LOG.warn("Could not notify about expiration of booking {}", event.payload().bookingId(), failure);
        }
    }

    private enum Availability {
        AVAILABLE, RESERVED, RENTED, UNAVAILABLE
    }

    record CarEvent(long carId, Availability availability) {
    }

    record BookingExpiry(long bookingId, OffsetDateTime expiredAt) {
    }

    record ExpiryEvent(String owner, BookingExpiry payload) {
    }

    record Envelope<T>(String type, T payload) {
    }
}
