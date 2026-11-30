package ru.carsharing.photos;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import ru.carsharing.api.ApiException;

@Service
public class PhotoUpload {

    private static final Logger LOG = LoggerFactory.getLogger(PhotoUpload.class);

    private final PrivatePhotoStorage storage;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    PhotoUpload(PrivatePhotoStorage storage, JdbcClient jdbc, PlatformTransactionManager manager) {
        this.storage = storage;
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public List<UploadedPhoto> before(long bookingId, Supplier<List<MultipartFile>> files,
                                      Supplier<OffsetDateTime> validateUnderLock) {
        return attach(bookingId, null, "BEFORE", files, validateUnderLock);
    }

    public List<UploadedPhoto> after(long tripId, Supplier<List<MultipartFile>> files,
                                     Supplier<OffsetDateTime> validateUnderLock) {
        return attach(null, tripId, "AFTER", files, validateUnderLock);
    }

    private List<UploadedPhoto> attach(Long bookingId, Long tripId, String kind, Supplier<List<MultipartFile>> files,
                                       Supplier<OffsetDateTime> validateUnderLock) {
        List<String> keys = storage.saveAll(files.get());
        var safeToDiscard = new AtomicBoolean(true);
        try {
            return transaction.execute(ignored -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        safeToDiscard.set(status == STATUS_ROLLED_BACK);
                    }
                });
                safeToDiscard.set(false);
                OffsetDateTime now = validateUnderLock.get();
                return keys.stream().map(key -> insert(bookingId, tripId, kind, key, now)).toList();
            });
        } catch (RuntimeException failure) {
            if (safeToDiscard.get()) {
                storage.discard(keys);
            } else {
                LOG.warn("Retaining {} photos after an uncertain transaction outcome, booking {}, trip {}",
                        kind, bookingId, tripId);
            }
            if (failure instanceof DataAccessException || failure instanceof TransactionException) {
                LOG.error("Could not attach {} photos to booking {}, trip {}", kind, bookingId, tripId, failure);
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PHOTO_STORAGE_UNAVAILABLE",
                        "Хранилище фотографий временно недоступно");
            }
            throw failure;
        }
    }

    private UploadedPhoto insert(Long bookingId, Long tripId, String kind, String key, OffsetDateTime now) {
        long id = jdbc.sql("""
                INSERT INTO photos (booking_id, trip_id, kind, storage_key, uploaded_at)
                VALUES (:bookingId, :tripId, :kind, :key, :now) RETURNING id
                """).param("bookingId", bookingId, Types.BIGINT).param("tripId", tripId, Types.BIGINT)
                .param("kind", kind).param("key", key).param("now", now).query(Long.class).single();
        return new UploadedPhoto(id);
    }

    public record UploadedPhoto(long photoId) {
    }
}
