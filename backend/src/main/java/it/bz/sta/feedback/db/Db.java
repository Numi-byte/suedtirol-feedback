package it.bz.sta.feedback.db;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Function;

/**
 * Runs database work the way Supabase/PostgREST did: one transaction per call,
 * with {@code auth.uid()} returning the signed-in user (or null for anonymous
 * visitors). The permission checks in the SQL functions therefore behave
 * exactly as before. The setting is transaction-local, so pooled connections
 * never carry a previous user's identity.
 */
@Component
public class Db {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public Db(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    public <T> T as(UUID userId, Function<JdbcTemplate, T> work) {
        return tx.execute(status -> {
            jdbc.queryForObject("select set_config('app.user_id', ?, true)", String.class,
                    userId == null ? "" : userId.toString());
            return work.apply(jdbc);
        });
    }

    public <T> T anonymous(Function<JdbcTemplate, T> work) {
        return as(null, work);
    }

    /** Runs a query that yields a single json/jsonb value and returns it as text. */
    public String json(UUID userId, String sql, Object... args) {
        return as(userId, jdbc -> {
            String value = jdbc.queryForObject(sql, String.class, args);
            return value == null ? "null" : value;
        });
    }

    /** Wraps a set-returning query so the whole result becomes one JSON array. */
    public static String jsonArray(String query) {
        return "select coalesce(jsonb_agg(to_jsonb(r)), '[]'::jsonb)::text from (" + query + ") r";
    }

    /** Executes a statement that returns rows we do not need (e.g. a void SQL function). */
    public static void call(JdbcTemplate jdbc, String sql, Object... args) {
        jdbc.query(sql, rs -> { }, args);
    }

    public boolean check(JdbcTemplate jdbc, String sql, Object... args) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, args));
    }
}
