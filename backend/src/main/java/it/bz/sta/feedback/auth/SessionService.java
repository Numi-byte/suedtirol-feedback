package it.bz.sta.feedback.auth;

import it.bz.sta.feedback.config.AppProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Opaque server-side sessions; the database stores only a hash of each token. */
@Service
public class SessionService {
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final AppProperties.Session settings;

    public SessionService(JdbcTemplate jdbc, AppProperties properties) {
        this.jdbc = jdbc;
        this.settings = properties.session();
    }

    public record Created(String token, Instant expiresAt) {}

    public Created create(UUID userId, String userAgent) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expiresAt = Instant.now().plus(settings.ttl());
        jdbc.update("insert into public.app_sessions(token_hash, user_id, expires_at, user_agent) values (?, ?, ?, ?)",
                hash(token), userId, Timestamp.from(expiresAt), userAgent == null ? null : userAgent.substring(0, Math.min(400, userAgent.length())));
        return new Created(token, expiresAt);
    }

    public UUID resolve(String token) {
        if (token == null || token.isBlank() || token.length() > 200) return null;
        List<UUID> ids = jdbc.queryForList("select user_id from public.app_sessions where token_hash = ? and expires_at > now()",
                UUID.class, hash(token));
        return ids.isEmpty() ? null : ids.getFirst();
    }

    public void revoke(String token) {
        if (token != null && !token.isBlank()) jdbc.update("delete from public.app_sessions where token_hash = ?", hash(token));
    }

    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT1M")
    public void cleanup() {
        jdbc.update("delete from public.app_sessions where expires_at <= now()");
        jdbc.update("delete from public.feedback_upload_capabilities where expires_at <= now() - interval '1 day'");
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
