package it.bz.sta.feedback.publicapi;

import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.storage.PhotoStorage;
import it.bz.sta.feedback.web.ApiException;
import it.bz.sta.feedback.web.ClientAddress;
import it.bz.sta.feedback.web.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.UUID;

/**
 * Replaces the Supabase Storage upload + register_feedback_photo call. The
 * report's one-time capability (created with the report) authorizes exactly
 * one photo; size, declared type and the file's real format are checked
 * against the current form settings before anything is stored.
 */
@RestController
@RequestMapping("/api/public/feedback")
public class PhotoUploadController {
    private static final Logger log = LoggerFactory.getLogger(PhotoUploadController.class);
    private static final Map<String, String> EXTENSIONS = Map.of("image/jpeg", "jpg", "image/png", "png", "image/webp", "webp");
    private static final int HARD_LIMIT = 10 * 1024 * 1024;

    private final Db db;
    private final PhotoStorage storage;
    private final RateLimiter rateLimiter;

    public PhotoUploadController(Db db, PhotoStorage storage, RateLimiter rateLimiter) {
        this.db = db;
        this.storage = storage;
        this.rateLimiter = rateLimiter;
    }

    /** Accepts multipart field {@code file}, or the raw image as the request body. */
    @PostMapping("/{feedbackId}/photo")
    public ResponseEntity<Void> upload(@PathVariable UUID feedbackId, @RequestParam("token") UUID token,
                                       @RequestPart(value = "file", required = false) MultipartFile file,
                                       HttpServletRequest request) throws IOException {
        rateLimiter.check("photo", ClientAddress.of(request));
        String contentType;
        byte[] content;
        if (file != null) {
            contentType = file.getContentType();
            if (file.getSize() > HARD_LIMIT) throw policy();
            content = file.getBytes();
        } else {
            contentType = request.getContentType();
            content = readLimited(request.getInputStream());
        }
        contentType = contentType == null ? null : contentType.split(";")[0].trim().toLowerCase();
        String extension = EXTENSIONS.get(contentType);
        if (extension == null || content.length == 0 || !matchesSignature(contentType, content)) throw policy();
        String path = feedbackId + "/" + token + "." + extension;

        boolean allowed = db.anonymous(jdbc -> Boolean.TRUE.equals(jdbc.queryForObject(
                "select public.feedback_upload_path_is_valid(?) and ? <= (select max_photo_bytes from public.feedback_form_settings where singleton)",
                Boolean.class, path, (long) content.length)));
        if (!allowed) {
            // Either the capability is unknown/expired/used (or the extension differs), or the file is too large.
            throw new ApiException(HttpStatus.FORBIDDEN, "42501", "Invalid or expired photo capability");
        }
        storage.put(path, content, contentType);
        try {
            final String type = contentType;
            db.anonymous(jdbc -> {
                Db.call(jdbc, "select public.register_feedback_photo(?, ?, ?, ?)", feedbackId, path, (long) content.length, type);
                return null;
            });
        } catch (RuntimeException ex) {
            try {
                storage.delete(path);
            } catch (RuntimeException cleanup) {
                log.warn("Could not remove unregistered photo {}", path, cleanup);
            }
            throw ex;
        }
        return ResponseEntity.noContent().build();
    }

    private static ApiException policy() {
        return new ApiException(HttpStatus.BAD_REQUEST, "Photo does not meet the current size/type policy");
    }

    private static byte[] readLimited(InputStream in) throws IOException {
        byte[] data = in.readNBytes(HARD_LIMIT + 1);
        if (data.length > HARD_LIMIT) throw policy();
        return data;
    }

    static boolean matchesSignature(String type, byte[] b) {
        return switch (type) {
            case "image/jpeg" -> b.length > 3 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8 && (b[2] & 0xff) == 0xff;
            case "image/png" -> b.length > 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
            case "image/webp" -> b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                    && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P';
            default -> false;
        };
    }
}
