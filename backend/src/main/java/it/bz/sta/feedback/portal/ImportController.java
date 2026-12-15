package it.bz.sta.feedback.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.bz.sta.feedback.auth.CurrentUser;
import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Batch imports (section "stops") and the municipality backfill (section
 * "database"). Rows use the field names of the SQL import functions; the
 * functions validate every row and check access themselves.
 */
@RestController
@RequestMapping(value = "/api/portal", produces = MediaType.APPLICATION_JSON_VALUE)
public class ImportController {
    private final Db db;
    private final ObjectMapper mapper;

    public ImportController(Db db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    public record StopPlaceBatch(JsonNode rows, Boolean published) {}
    public record Batch(JsonNode rows) {}

    /** CSV stop places: rows of {name_de,name_it,name_en,stop_code,id_version,publication_timestamp,latitude,longitude}. */
    @PostMapping(value = "/imports/stop-places", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> stopPlaces(@RequestBody StopPlaceBatch batch) throws Exception {
        JsonNode rows = rows(batch == null ? null : batch.rows());
        String json = mapper.writeValueAsString(rows);
        Integer imported = db.as(CurrentUser.required().id(), jdbc -> jdbc.queryForObject(
                "select public.import_stop_place_batch(?::jsonb, ?)", Integer.class, json,
                batch.published() != null && batch.published()));
        return Map.of("imported", imported, "skipped", rows.size() - imported);
    }

    /** CSV stop points: rows of {id_version,point_number,latitude,longitude,name_de,name_it}. */
    @PostMapping(value = "/imports/stop-points", consumes = MediaType.APPLICATION_JSON_VALUE)
    public String stopPoints(@RequestBody Batch batch) throws Exception {
        JsonNode rows = rows(batch == null ? null : batch.rows());
        return db.json(CurrentUser.required().id(), "select public.import_stop_point_batch(?::jsonb)::text", mapper.writeValueAsString(rows));
    }

    /** EFA stop places: rows of {id_version,stop_id,name_it,latitude,longitude}. */
    @PostMapping(value = "/imports/efa-stop-places", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> efa(@RequestBody Batch batch) throws Exception {
        JsonNode rows = rows(batch == null ? null : batch.rows());
        String json = mapper.writeValueAsString(rows);
        Integer imported = db.as(CurrentUser.required().id(), jdbc -> jdbc.queryForObject(
                "select public.import_efa_stop_place_batch(?::jsonb)", Integer.class, json));
        return Map.of("imported", imported);
    }

    /** Places whose German or Italian municipality is missing, keyset-paged by id (includes archived places). */
    @GetMapping("/municipalities/missing")
    public String missing(@RequestParam(required = false) java.util.UUID after, @RequestParam(defaultValue = "250") int limit) {
        return db.json(CurrentUser.required().id(), Db.jsonArray("select * from public.list_stops_missing_municipality(?, ?)"), after, limit);
    }

    /** Rows of {id,source_id,municipality_de,municipality_it}; returns {updated, details}. */
    @PostMapping(value = "/municipalities/fill", consumes = MediaType.APPLICATION_JSON_VALUE)
    public String fill(@RequestBody Batch batch) throws Exception {
        JsonNode rows = rows(batch == null ? null : batch.rows());
        return db.json(CurrentUser.required().id(), "select public.fill_missing_stop_municipalities(?::jsonb)::text", mapper.writeValueAsString(rows));
    }

    private static JsonNode rows(JsonNode rows) {
        if (rows == null || !rows.isArray() || rows.isEmpty() || rows.size() > 250) {
            throw ApiException.badRequest("An import batch must contain between 1 and 250 rows.");
        }
        return rows;
    }
}
