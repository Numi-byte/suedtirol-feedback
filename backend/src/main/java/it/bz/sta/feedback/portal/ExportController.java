package it.bz.sta.feedback.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.bz.sta.feedback.auth.CurrentUser;
import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CSV exports of places, points and feedback with the same columns, filters,
 * formula protection and limits (100 000 rows / 32 MiB) as the portal's
 * former export route. Rows are read in id order in batches of 500.
 */
@RestController
@RequestMapping("/api/portal/exports")
public class ExportController {
    private static final int MAX_ROWS = 100_000;
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final Pattern FORMULA = Pattern.compile("^[\\s\\uFEFF]*[=+\\-@\\t\\r\\n].*", Pattern.DOTALL);
    private static final String PARENT = """
            b.name_de as place_name_de, b.name_it as place_name_it, b.name_en as place_name_en,
            b.municipality_de as municipality_de, b.municipality_it as municipality_it""";
    private static final Map<String, List<String>> EMPTY_HEADERS = Map.of(
            "places", List.of("id", "name_de", "name_it", "name_en"),
            "points", List.of("id", "stop_place_id", "name_de", "name_it", "point_number"),
            "feedback", List.of("id", "bus_stop_id", "stop_point_id", "description", "status", "reply_body"));

    private final Db db;
    private final ObjectMapper mapper;

    public ExportController(Db db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @GetMapping("/{table}")
    public ResponseEntity<byte[]> export(@PathVariable String table, @RequestParam(defaultValue = "all") String scope,
                                         @RequestParam(required = false) String q, @RequestParam(required = false) String missing,
                                         @RequestParam(required = false) UUID place, @RequestParam(defaultValue = "all") String replies) throws Exception {
        if (!EMPTY_HEADERS.containsKey(table)) throw ApiException.badRequest("Invalid export.");
        if (!scope.matches("all|active|archived")) throw ApiException.badRequest("Invalid scope.");
        if (!replies.matches("all|replied|unreplied")) throw ApiException.badRequest("Invalid reply selection.");

        List<Object> args = new ArrayList<>();
        String query = switch (table) {
            case "places" -> {
                StopSearch.Clause search = StopSearch.of(q, "s");
                args.addAll(search.args());
                yield "select s.* from public.bus_stops s where " + search.sql()
                        + (scope.equals("active") ? " and s.archived_at is null" : scope.equals("archived") ? " and s.archived_at is not null" : "")
                        + ("1".equals(missing) ? " and s.municipality_names_missing" : "")
                        + " and (?::uuid is null or s.id > ?::uuid) order by s.id limit 500";
            }
            case "points" -> {
                args.add(place);
                args.add(place);
                yield "select p.*, " + PARENT + " from public.stop_points p join public.bus_stops b on b.id = p.stop_place_id"
                        + " where (?::uuid is null or p.stop_place_id = ?::uuid) and (?::uuid is null or p.id > ?::uuid) order by p.id limit 500";
            }
            default -> {
                args.add(replies);
                args.add(replies);
                yield """
                        select f.*, %s, sp.point_number, sp.name_de as point_name_de, sp.name_it as point_name_it,
                          coalesce(cat.slugs, '') as category_slugs, coalesce(cat.de, '') as categories_de,
                          coalesce(cat.it, '') as categories_it, coalesce(cat.en, '') as categories_en,
                          (select count(*) from public.stop_feedback_photos ph where ph.feedback_id = f.id) as photo_count,
                          r.id as reply_id, r.body as reply_body, r.author_id as reply_author_id,
                          r.created_at as reply_created_at, r.updated_at as reply_updated_at
                        from public.stop_feedback f
                        join public.bus_stops b on b.id = f.bus_stop_id
                        left join public.stop_points sp on sp.id = f.stop_point_id
                        left join public.feedback_replies r on r.feedback_id = f.id
                        left join lateral (select string_agg(c.category_slug, ' | ' order by d.sort_order) as slugs,
                            string_agg(d.label_de, ' | ' order by d.sort_order) as de, string_agg(d.label_it, ' | ' order by d.sort_order) as it,
                            string_agg(d.label_en, ' | ' order by d.sort_order) as en
                          from public.stop_feedback_categories c join public.feedback_categories d on d.slug = c.category_slug
                          where c.feedback_id = f.id) cat on true
                        where %s and (?::uuid is null or f.id > ?::uuid) order by f.id limit 500""".formatted(PARENT, FeedbackSql.REPLY_FILTER);
            }
        };
        String sql = "select coalesce(json_agg(row_to_json(x)), '[]'::json)::text from (" + query + ") x";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("﻿".getBytes(StandardCharsets.UTF_8));
        long deadline = System.currentTimeMillis() + 45_000;
        UUID userId = CurrentUser.required().id();
        db.as(userId, jdbc -> {
            AccessService.require(jdbc, table.equals("feedback") ? "feedback" : "database");
            return null;
        });
        List<String> columns = null;
        String cursor = null;
        int rows = 0;
        while (true) {
            if (System.currentTimeMillis() > deadline) throw tooLarge();
            List<Object> batchArgs = new ArrayList<>(args);
            batchArgs.add(cursor);
            batchArgs.add(cursor);
            String json = db.json(userId, sql, batchArgs.toArray());
            JsonNode batch = mapper.readTree(json);
            if (batch.isEmpty()) break;
            for (JsonNode row : batch) {
                if (++rows > MAX_ROWS) throw tooLarge();
                if (columns == null) {
                    columns = new ArrayList<>();
                    for (Iterator<String> it = row.fieldNames(); it.hasNext(); ) columns.add(it.next());
                    write(out, csvLine(columns.stream().map(c -> (JsonNode) mapper.getNodeFactory().textNode(c)).toList()));
                }
                List<JsonNode> values = new ArrayList<>();
                for (String column : columns) values.add(row.get(column));
                write(out, csvLine(values));
                cursor = row.path("id").asText();
            }
        }
        if (columns == null) {
            write(out, csvLine(EMPTY_HEADERS.get(table).stream().map(c -> (JsonNode) mapper.getNodeFactory().textNode(c)).toList()));
        }
        String date = LocalDate.now(ZoneId.of("Europe/Berlin")).toString();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + table + "-" + date + ".csv\"")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(out.toByteArray());
    }

    private static ApiException tooLarge() {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "Export too large or timed out. Narrow the selection and retry.");
    }

    private static void write(ByteArrayOutputStream out, String line) {
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        if (out.size() + bytes.length > MAX_BYTES) throw tooLarge();
        out.writeBytes(bytes);
    }

    /** RFC 4180 cells; strings that a spreadsheet would treat as a formula get a leading apostrophe. */
    static String csvCell(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) return "\"\"";
        String text = value.isTextual() ? value.asText() : value.isValueNode() ? value.asText() : value.toString();
        if (value.isTextual() && FORMULA.matcher(text).matches()) text = "'" + text;
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    static String csvLine(List<JsonNode> values) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) line.append(',');
            line.append(csvCell(values.get(i)));
        }
        return line.append("\r\n").toString();
    }
}
