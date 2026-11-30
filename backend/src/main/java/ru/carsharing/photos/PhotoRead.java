package ru.carsharing.photos;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import ru.carsharing.api.ApiException;
import ru.carsharing.rental.RentalResources;

@Service
class PhotoRead {

    private final JdbcClient jdbc;
    private final RentalResources resources;
    private final PrivatePhotoStorage storage;

    PhotoRead(JdbcClient jdbc, RentalResources resources, PrivatePhotoStorage storage) {
        this.jdbc = jdbc;
        this.resources = resources;
        this.storage = storage;
    }

    PrivatePhotoStorage.Content content(String email, long photoId) {
        long userId = resources.findUser(email)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Войдите в систему"));
        AuthorizedFile photo = jdbc.sql("""
                SELECT p.storage_key, b.user_id
                FROM photos p LEFT JOIN trips t ON t.id = p.trip_id
                JOIN bookings b ON b.id = COALESCE(p.booking_id, t.booking_id)
                WHERE p.id = :id
                """).param("id", photoId).query(AuthorizedFile.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PHOTO_NOT_FOUND", "Фотография не найдена"));
        if (photo.userId() != userId) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Фотография принадлежит другому пользователю");
        }
        return storage.read(photo.storageKey());
    }

    private record AuthorizedFile(String storageKey, long userId) {
    }
}
