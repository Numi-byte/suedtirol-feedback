package it.bz.sta.feedback.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.bz.sta.feedback.auth.CurrentUser;
import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Feedback form settings (section "feedbackSettings"): photos, categories, order. */
@RestController
@RequestMapping(value = "/api/portal/feedback-settings", produces = MediaType.APPLICATION_JSON_VALUE)
public class FeedbackSettingsController {
    private final Db db;
    private final ObjectMapper mapper;

    public FeedbackSettingsController(Db db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @GetMapping
    public String config() {
        return db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "feedbackSettings");
            return jdbc.queryForObject("select public.get_feedback_form_config()::text", String.class);
        });
    }

    public record PhotoSettings(Boolean photosEnabled, Integer maxPhotoBytes) {}

    @PutMapping(value = "/photos", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> photos(@RequestBody PhotoSettings request) {
        if (request == null) throw ApiException.badRequest("Photo settings are required.");
        db.as(CurrentUser.required().id(), jdbc -> {
            Db.call(jdbc, "select public.set_feedback_photo_settings(?, ?)", request.photosEnabled(), request.maxPhotoBytes());
            return null;
        });
        return Map.of("success", true);
    }

    /**
     * Creates or updates a category. {@code icon} is the sanitized icon JSON the
     * portal produces from an uploaded SVG; it is applied only if replaceIcon is true
     * (null + replaceIcon removes the icon). position null keeps the current order.
     */
    public record CategoryRequest(String labelDe, String labelIt, String labelEn, Boolean active, Integer position,
                                  JsonNode icon, Boolean replaceIcon) {}

    @PutMapping(value = "/categories/{slug}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> category(@PathVariable String slug, @RequestBody CategoryRequest r) throws Exception {
        if (r == null) throw ApiException.badRequest("Category data is required.");
        String icon = r.icon() == null || r.icon().isNull() ? null : mapper.writeValueAsString(r.icon());
        db.as(CurrentUser.required().id(), jdbc -> {
            Db.call(jdbc, "select public.save_feedback_category(?, ?, ?, ?, ?, ?, ?::jsonb, ?)", slug.trim(), r.labelDe(), r.labelIt(),
                    r.labelEn(), r.active(), r.position(), icon, r.replaceIcon() != null && r.replaceIcon());
            return null;
        });
        return Map.of("success", true);
    }

    /** {@code expected} is the order the editor was opened with; a concurrent change returns 409 (code 40001). */
    public record OrderRequest(List<String> slugs, List<String> expected) {}

    @PutMapping(value = "/category-order", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> order(@RequestBody OrderRequest r) {
        if (r == null || r.slugs() == null || r.expected() == null) throw ApiException.badRequest("Supply each category exactly once");
        db.as(CurrentUser.required().id(), jdbc -> {
            Db.call(jdbc, "select public.reorder_feedback_categories(?::text[], ?::text[])",
                    r.slugs().toArray(String[]::new), r.expected().toArray(String[]::new));
            return null;
        });
        return Map.of("success", true);
    }
}
