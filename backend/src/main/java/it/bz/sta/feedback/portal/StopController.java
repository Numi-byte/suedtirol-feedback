package it.bz.sta.feedback.portal;

import it.bz.sta.feedback.auth.CurrentUser;
import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Stop places and stop points (section "database"). Stops are archived, never deleted. */
@RestController
@RequestMapping(value = "/api/portal", produces = MediaType.APPLICATION_JSON_VALUE)
public class StopController {
    static final String STOP_FIELDS = "id,name_de,name_it,name_en,municipality,municipality_de,municipality_it,stop_code,latitude,longitude,is_accessible,is_published,archived_at";
    private final Db db;

    public StopController(Db db) {
        this.db = db;
    }

    /** Paged list: scope=active (newest first) or archived (recently archived first). */
    @GetMapping("/stops")
    public String list(@RequestParam(defaultValue = "active") String scope, @RequestParam(required = false) String q,
                       @RequestParam(defaultValue = "false") boolean missing,
                       @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int pageSize) {
        if (!scope.matches("active|archived")) throw ApiException.badRequest("Invalid scope.");
        if (pageSize < 1 || pageSize > 250 || page < 1 || page > 1_000_000) throw ApiException.badRequest("Invalid page.");
        boolean archived = scope.equals("archived");
        StopSearch.Clause search = archived ? StopSearch.of(null, "s") : StopSearch.of(q, "s");
        String where = (archived ? "s.archived_at is not null" : "s.archived_at is null") + " and " + search.sql()
                + (missing ? " and s.municipality_names_missing" : "");
        String order = archived ? "s.archived_at desc, s.id" : "s.created_at desc, s.id";
        return db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "database");
            long count = jdbc.queryForObject("select count(*) from public.bus_stops s where " + where, Long.class, search.args().toArray());
            long pageCount = Math.max(1, (count + pageSize - 1) / pageSize);
            long current = Math.min(page, pageCount);
            List<Object> args = new ArrayList<>(search.args());
            args.add(pageSize);
            args.add((current - 1) * pageSize);
            args.add(count);
            args.add(current);
            args.add(pageCount);
            return jdbc.queryForObject("""
                    select jsonb_build_object(
                      'rows', coalesce((select jsonb_agg(to_jsonb(p) - 'ord' order by p.ord) from (
                          select %s, row_number() over (order by %s) as ord from public.bus_stops s where %s
                          order by %s limit ? offset ?) p), '[]'::jsonb) ,
                      'count', ?::bigint, 'page', ?::bigint, 'pageCount', ?::bigint,
                      'activeTotal', (select count(*) from public.bus_stops where archived_at is null))::text
                    """.formatted(prefixed(), order, where, order), String.class, args.toArray());
        });
    }

    private static String prefixed() {
        return String.join(",", java.util.Arrays.stream(STOP_FIELDS.split(",")).map(c -> "s." + c).toList());
    }

    /** One active stop with all its points (for the editor). */
    @GetMapping("/stops/{id}")
    public String get(@PathVariable UUID id) {
        String json = db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "database");
            return jdbc.queryForObject("""
                    select (select to_jsonb(s) || jsonb_build_object('stop_points', coalesce((
                        select jsonb_agg(jsonb_build_object('id', p.id, 'point_number', p.point_number, 'name_de', p.name_de,
                          'name_it', p.name_it, 'transport_type', p.transport_type) order by p.point_number, p.id)
                        from public.stop_points p where p.stop_place_id = s.id), '[]'::jsonb))
                      from (select %s from public.bus_stops s where s.id = ? and s.archived_at is null) s)::text
                    """.formatted(prefixed()), String.class, id);
        });
        if (json == null) throw ApiException.notFound("Bus stop not found");
        return json;
    }

    public record StopRequest(String name_de, String name_it, String name_en, String municipality_de, String municipality_it,
                              String stop_code, Double latitude, Double longitude, Boolean is_accessible, Boolean is_published) {}

    private record Fields(String de, String it, String en, String munDe, String munIt, String code, double lat, double lon,
                          boolean accessible, boolean published) {}

    private static Fields read(StopRequest r) {
        if (r == null || r.latitude() == null || r.longitude() == null || !Double.isFinite(r.latitude()) || !Double.isFinite(r.longitude())) {
            throw ApiException.badRequest("Valid coordinates are required.");
        }
        String munDe = trim(r.municipality_de()), munIt = trim(r.municipality_it());
        if (munDe.isEmpty() || munIt.isEmpty()) throw ApiException.badRequest("German and Italian municipality names are required.");
        String code = trim(r.stop_code());
        return new Fields(trim(r.name_de()), trim(r.name_it()), trim(r.name_en()), munDe, munIt, code.isEmpty() ? null : code,
                r.latitude(), r.longitude(), Boolean.TRUE.equals(r.is_accessible()), Boolean.TRUE.equals(r.is_published()));
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    @PostMapping(value = "/stops", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> create(@RequestBody StopRequest request) {
        Fields f = read(request);
        UUID id = db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "database");
            return jdbc.queryForObject("""
                    insert into public.bus_stops(name_de, name_it, name_en, municipality, municipality_de, municipality_it, stop_code,
                      latitude, longitude, is_accessible, is_published, created_by)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, auth.uid()) returning id""", UUID.class,
                    f.de(), f.it(), f.en(), f.munIt(), f.munDe(), f.munIt(), f.code(), f.lat(), f.lon(), f.accessible(), f.published());
        });
        return Map.of("success", true, "createdId", id);
    }

    @PutMapping(value = "/stops/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> update(@PathVariable UUID id, @RequestBody StopRequest request) {
        Fields f = read(request);
        mutate(jdbc -> jdbc.update("""
                update public.bus_stops set name_de = ?, name_it = ?, name_en = ?, municipality = ?, municipality_de = ?, municipality_it = ?,
                  stop_code = ?, latitude = ?, longitude = ?, is_accessible = ?, is_published = ?, updated_at = now() where id = ?""",
                f.de(), f.it(), f.en(), f.munIt(), f.munDe(), f.munIt(), f.code(), f.lat(), f.lon(), f.accessible(), f.published(), id));
        return Map.of("success", true);
    }

    /** Soft delete so reports and their original references remain intact. */
    @PostMapping("/stops/{id}/archive")
    public Map<String, Object> archive(@PathVariable UUID id) {
        mutate(jdbc -> jdbc.update("update public.bus_stops set archived_at = now(), is_published = false, updated_at = now() where id = ?", id));
        return Map.of("success", true, "archivedId", id);
    }

    @PostMapping("/stops/{id}/restore")
    public Map<String, Object> restore(@PathVariable UUID id) {
        mutate(jdbc -> jdbc.update("update public.bus_stops set archived_at = null, updated_at = now() where id = ?", id));
        return Map.of("success", true);
    }

    public record TransportRequest(UUID stop_place_id, String transport_type) {}

    @PutMapping(value = "/stop-points/{id}/transport-type", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> transport(@PathVariable UUID id, @RequestBody TransportRequest request) {
        if (request == null || request.stop_place_id() == null || request.transport_type() == null
                || !request.transport_type().matches("bus|train|cable_car")) {
            throw ApiException.badRequest("Invalid stop point or transport type.");
        }
        mutate(jdbc -> jdbc.update("update public.stop_points set transport_type = ?, updated_at = now() where id = ? and stop_place_id = ?",
                request.transport_type(), id, request.stop_place_id()));
        return Map.of("success", true);
    }

    private void mutate(java.util.function.ToIntFunction<JdbcTemplate> update) {
        int rows = db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "database");
            return update.applyAsInt(jdbc);
        });
        if (rows != 1) throw ApiException.notFound("Bus stop not found");
    }
}
