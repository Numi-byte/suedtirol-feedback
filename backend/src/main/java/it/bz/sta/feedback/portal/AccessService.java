package it.bz.sta.feedback.portal;

import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Section rights, evaluated by the same SQL functions the Supabase portal used. */
@Service
public class AccessService {
    public static final String[] SECTIONS = {"feedback", "stops", "database", "users", "feedbackSettings"};
    private final Db db;

    public AccessService(Db db) {
        this.db = db;
    }

    public Map<String, Boolean> access(UUID userId) {
        return db.as(userId, jdbc -> {
            Map<String, Object> row = jdbc.queryForMap("""
                    select public.portal_has_access('feedback') as feedback, public.portal_has_access('stops') as stops,
                      public.portal_has_access('database') as database, public.is_portal_owner() as users,
                      public.portal_has_access('feedbackSettings') as "feedbackSettings"
                    """);
            Map<String, Boolean> result = new LinkedHashMap<>();
            for (String section : SECTIONS) result.put(section, Boolean.TRUE.equals(row.get(section)));
            return result;
        });
    }

    /** Throws 403 unless the transaction's user may use {@code section}. Call inside {@link Db#as}. */
    public static void require(JdbcTemplate jdbc, String section) {
        String sql = "users".equals(section) ? "select public.is_portal_owner()" : "select public.portal_has_access(?)";
        Boolean ok = "users".equals(section) ? jdbc.queryForObject(sql, Boolean.class) : jdbc.queryForObject(sql, Boolean.class, section);
        if (!Boolean.TRUE.equals(ok)) throw ApiException.forbidden("You do not have access to this section.");
    }
}
