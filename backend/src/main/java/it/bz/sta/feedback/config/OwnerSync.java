package it.bz.sta.feedback.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Keeps the database's owner e-mail equal to the configured one
 * (app.portal.owner-email, default Numair.Ahmed@sta.bz.it). The owner holds
 * every right, including user management, once signed in with Microsoft.
 */
@Component
public class OwnerSync {
    private static final Logger log = LoggerFactory.getLogger(OwnerSync.class);
    private final JdbcTemplate jdbc;
    private final AppProperties properties;

    public OwnerSync(JdbcTemplate jdbc, AppProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void sync() {
        String email = properties.portal().ownerEmail();
        if (email == null || !email.contains("@")) throw new IllegalStateException("app.portal.owner-email must be an e-mail address");
        int changed = jdbc.update("update public.portal_settings set owner_email = ?, updated_at = now() where singleton and owner_email <> ?",
                email.trim(), email.trim());
        if (changed > 0) log.info("Portal owner set to {}", email.trim());
    }
}
