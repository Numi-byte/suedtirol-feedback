package it.bz.sta.feedback.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.bz.sta.feedback.auth.CurrentUser;
import it.bz.sta.feedback.config.AppProperties;
import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.storage.PhotoStorage;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** Feedback inbox, replies and status (section "feedback"). */
@RestController
@RequestMapping(value = "/api/portal/feedback", produces = MediaType.APPLICATION_JSON_VALUE)
public class FeedbackController {
    private final Db db;
    private final PhotoStorage storage;
    private final ObjectMapper mapper;
    private final AppProperties properties;

    public FeedbackController(Db db, PhotoStorage storage, ObjectMapper mapper, AppProperties properties) {
        this.db = db;
        this.storage = storage;
        this.mapper = mapper;
        this.properties = properties;
    }

    /**
     * One page of reports, newest first, with the counts the inbox header shows.
     * Each photo carries a short-lived signed URL ({@code signed_url}).
     */
    @GetMapping
    public JsonNode inbox(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize,
                          @RequestParam(defaultValue = "all") String replies) throws Exception {
        if (!replies.matches("all|replied|unreplied")) throw ApiException.badRequest("Invalid reply selection.");
        if (pageSize < 1 || pageSize > 100 || page < 1 || page > 100_000) throw ApiException.badRequest("Invalid page.");
        String json = db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "feedback");
            long count = jdbc.queryForObject("select count(*) from public.stop_feedback f where " + FeedbackSql.REPLY_FILTER,
                    Long.class, replies, replies);
            long pageCount = Math.max(1, (count + pageSize - 1) / pageSize);
            long current = Math.min(page, pageCount);
            return jdbc.queryForObject("""
                    select jsonb_build_object(
                      'rows', coalesce((select jsonb_agg(row_json order by created_at desc, id desc) from (
                          select %s as row_json, f.created_at, f.id from public.stop_feedback f where %s
                          order by f.created_at desc, f.id desc limit ? offset ?) p), '[]'::jsonb),
                      'count', ?::bigint, 'page', ?::bigint, 'pageCount', ?::bigint, 'pageSize', ?::int,
                      'total', (select count(*) from public.stop_feedback),
                      'newCount', (select count(*) from public.stop_feedback where status = 'new'),
                      'canReply', public.can_reply_to_feedback())::text
                    """.formatted(FeedbackSql.ROW_JSON, FeedbackSql.REPLY_FILTER), String.class,
                    replies, replies, pageSize, (current - 1) * pageSize, count, current, pageCount, pageSize);
        });
        JsonNode result = mapper.readTree(json);
        for (JsonNode row : result.path("rows")) {
            for (JsonNode photo : row.path("stop_feedback_photos")) {
                ((ObjectNode) photo).put("signed_url", storage.presignedGetUrl(photo.path("storage_path").asText(), properties.s3().presignTtl()));
            }
        }
        return result;
    }

    public record ReplyRequest(String body) {}

    @PutMapping(value = "/{feedbackId}/reply", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> reply(@PathVariable UUID feedbackId, @RequestBody ReplyRequest request) {
        db.as(CurrentUser.required().id(), jdbc -> {
            Db.call(jdbc, "select public.reply_to_feedback(?, ?)", feedbackId, request == null ? null : request.body());
            return null;
        });
        return Map.of("success", true);
    }

    public record StatusRequest(String status) {}

    @PutMapping(value = "/{feedbackId}/status", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> status(@PathVariable UUID feedbackId, @RequestBody StatusRequest request) {
        db.as(CurrentUser.required().id(), jdbc -> {
            Db.call(jdbc, "select public.update_feedback_status(?, ?)", feedbackId, request == null ? null : request.status());
            return null;
        });
        return Map.of("success", true);
    }

    /** Photo link on demand (e.g. after the inbox's links expired). */
    @GetMapping("/photos/{photoId}")
    public Map<String, Object> photo(@PathVariable UUID photoId) {
        String path = db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "feedback");
            return jdbc.queryForList("select storage_path from public.stop_feedback_photos where id = ?", String.class, photoId)
                    .stream().findFirst().orElseThrow(() -> ApiException.notFound("Photo not found"));
        });
        return Map.of("signed_url", storage.presignedGetUrl(path, properties.s3().presignTtl()));
    }
}
