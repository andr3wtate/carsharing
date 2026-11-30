package ru.carsharing.photos;

import java.security.Principal;

import jakarta.validation.constraints.Positive;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/photos")
class PhotoController {

    private final PhotoRead photos;

    PhotoController(PhotoRead photos) {
        this.photos = photos;
    }

    @GetMapping("/{photoId}/content")
    ResponseEntity<byte[]> content(@PathVariable("photoId") @Positive long photoId, Principal principal) {
        var photo = photos.content(principal.getName(), photoId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(photo.type()).body(photo.bytes());
    }
}
