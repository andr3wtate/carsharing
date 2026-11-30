package ru.carsharing.photos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.FileImageInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import ru.carsharing.api.ApiException;

@Component
public class PrivatePhotoStorage {

    private static final Logger LOG = LoggerFactory.getLogger(PrivatePhotoStorage.class);
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final int VALIDATION_SAMPLE_SIZE = 1024;
    private static final Pattern STORAGE_KEY = Pattern.compile("[a-zA-Z0-9_-]+\\.(jpg|jpeg|png)");

    private final Path directory;

    public PrivatePhotoStorage(@Value("${carsharing.photos.directory}") String directory) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    public List<String> saveAll(List<MultipartFile> files) {
        if (files.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PHOTOS_REQUIRED", "Добавьте хотя бы одну фотографию");
        }
        List<String> stored = new ArrayList<>();
        try {
            for (MultipartFile file : files) {
                stored.add(save(file));
            }
            return stored;
        } catch (RuntimeException failure) {
            discard(stored);
            throw failure;
        }
    }

    public void discard(List<String> keys) {
        for (String key : keys) {
            delete(directory.resolve(key));
        }
    }

    Content read(String key) {
        if (!STORAGE_KEY.matcher(key).matches()) {
            throw noContent();
        }
        Path file = directory.resolve(key);
        try {
            var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() == 0 || attributes.size() > MAX_BYTES) {
                throw noContent();
            }
            try (var source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = source.readNBytes(MAX_BYTES + 1);
                if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                    throw noContent();
                }
                return new Content(bytes, key.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.IMAGE_JPEG);
            }
        } catch (NoSuchFileException missing) {
            throw noContent();
        } catch (IOException failure) {
            LOG.error("Could not read a private photo", failure);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PHOTO_STORAGE_UNAVAILABLE",
                    "Хранилище фотографий временно недоступно");
        }
    }

    private String save(MultipartFile file) {
        checkSize(file.getSize());
        Path pending = null;
        try {
            Files.createDirectories(directory);
            pending = Files.createTempFile(directory, "upload-", ".part");
            try (var source = file.getInputStream(); var target = Files.newOutputStream(pending)) {
                long copied = source.transferTo(target);
                checkSize(copied);
            }
            String key = UUID.randomUUID() + validateImage(pending);
            Files.move(pending, directory.resolve(key));
            pending = null;
            return key;
        } catch (IOException failure) {
            LOG.error("Could not save a private photo", failure);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PHOTO_STORAGE_UNAVAILABLE",
                    "Хранилище фотографий временно недоступно");
        } finally {
            if (pending != null) {
                delete(pending);
            }
        }
    }

    private static void checkSize(long size) {
        if (size > MAX_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "PHOTO_TOO_LARGE", "Размер файла превышает 10 МБ");
        }
        if (size == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EMPTY_PHOTO", "Фотография пуста");
        }
    }

    private static String validateImage(Path path) throws IOException {
        try (var input = new FileImageInputStream(path.toFile())) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw invalidImage();
            }
            var reader = readers.next();
            try {
                String extension = switch (reader.getFormatName().toLowerCase(Locale.ROOT)) {
                    case "jpeg" -> ".jpg";
                    case "png" -> ".png";
                    default -> throw invalidImage();
                };
                if (extension.equals(".png")) {
                    if (!PngIntegrity.isValid(input)) {
                        throw invalidImage();
                    }
                    input.seek(0);
                }
                var warning = new AtomicBoolean();
                reader.addIIOReadWarningListener((ignored, message) -> warning.set(true));
                reader.setInput(input, true, true);
                int longestSide = Math.max(reader.getWidth(0), reader.getHeight(0));
                int sample = Math.max(1, Math.ceilDiv(longestSide, VALIDATION_SAMPLE_SIZE));
                var parameters = reader.getDefaultReadParam();
                parameters.setSourceSubsampling(sample, sample, 0, 0);
                reader.read(0, parameters);
                if (warning.get()) {
                    throw invalidImage();
                }
                return extension;
            } catch (IOException | IllegalArgumentException failure) {
                throw invalidImage();
            } finally {
                reader.dispose();
            }
        }
    }

    private static ApiException invalidImage() {
        return new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_PHOTO", "Загрузите корректный JPEG или PNG");
    }

    private static ApiException noContent() {
        return new ApiException(HttpStatus.NOT_FOUND, "PHOTO_CONTENT_NOT_FOUND", "Файл фотографии не найден");
    }

    private static void delete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException failure) {
            LOG.error("Could not remove private photo file {}", path.getFileName(), failure);
        }
    }

    record Content(byte[] bytes, MediaType type) {
    }
}
