package it.bz.sta.feedback.publicapi;

import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.web.ApiException;
import it.bz.sta.feedback.web.ClientAddress;
import it.bz.sta.feedback.web.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Anonymous endpoints used by the public feedback site. Each one calls the
 * same SQL function the site used to call through Supabase's REST API, so
 * results and validation rules are identical (snake_case JSON as before).
 */
@RestController
@RequestMapping(value = "/api/public", produces = MediaType.APPLICATION_JSON_VALUE)
public class PublicController {
    private final Db db;
    private final RateLimiter rateLimiter;

    public PublicController(Db db, RateLimiter rateLimiter) {
        this.db = db;
        this.rateLimiter = rateLimiter;
    }

    /** Published stops with feedback counts and point names for search (list_published_stop_search). */
    @GetMapping("/stops")
    public ResponseEntity<String> stops() {
        return cached(db.json(null, Db.jsonArray("select * from public.list_published_stop_search()")), Duration.ofSeconds(60));
    }

    @GetMapping("/stops/{placeId}/points")
    public ResponseEntity<String> points(@PathVariable UUID placeId) {
        return cached(db.json(null, Db.jsonArray("select * from public.list_published_stop_points(?)"), placeId), Duration.ofSeconds(60));
    }

    @GetMapping("/stop-points/{pointId}")
    public ResponseEntity<String> point(@PathVariable UUID pointId) {
        String json = db.json(null, "select to_jsonb(p)::text from public.get_published_stop_point(?) p", pointId);
        if ("null".equals(json)) throw ApiException.notFound("Published stop point not found");
        return ResponseEntity.ok(json);
    }

    /** Recent reports at a point with their public replies; no private fields. */
    @GetMapping("/stop-points/{pointId}/threads")
    public ResponseEntity<String> threads(@PathVariable UUID pointId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(db.json(null, Db.jsonArray("select * from public.list_public_stop_point_threads(?)"), pointId));
    }

    @GetMapping("/feedback-form-config")
    public ResponseEntity<String> formConfig() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(db.json(null, "select public.get_feedback_form_config()::text"));
    }

    public record FeedbackRequest(UUID stopPointId, List<String> categories, String severity, String description,
                                  String email, Boolean consentToContact, String language,
                                  UUID uploadToken, String photoExtension) {}

    /**
     * Creates a report (create_stop_point_feedback). When a photo will follow,
     * the client sends a fresh random uploadToken and the extension; the photo
     * is then uploaded to {@code /feedback/{id}/photo?token=...} within 15 minutes.
     */
    @PostMapping(value = "/feedback", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> createFeedback(@RequestBody FeedbackRequest r, HttpServletRequest request) {
        if (r == null || r.stopPointId() == null) throw ApiException.badRequest("Select a stop point before submitting feedback");
        rateLimiter.check("feedback", ClientAddress.of(request));
        String[] categories = r.categories() == null ? new String[0] : r.categories().toArray(String[]::new);
        UUID id = db.anonymous(jdbc -> jdbc.queryForObject(
                "select public.create_stop_point_feedback(?, ?::text[], ?, ?, ?, ?, ?, ?, ?)", UUID.class,
                r.stopPointId(), categories, blankToNull(r.severity()), r.description(), r.email(),
                r.consentToContact() == null ? Boolean.FALSE : r.consentToContact(),
                r.language() == null ? "de" : r.language(), r.uploadToken(), blankToNull(r.photoExtension())));
        return Map.of("id", id);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static ResponseEntity<String> cached(String body, Duration maxAge) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(maxAge).cachePublic()).body(body);
    }
}
