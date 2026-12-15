package it.bz.sta.feedback.portal;

import it.bz.sta.feedback.auth.CurrentUser;
import it.bz.sta.feedback.db.Db;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * User management for the owner (Numair.Ahmed@sta.bz.it by default). With
 * Microsoft sign-in there are no passwords: the owner registers a person's
 * Microsoft e-mail and chooses their sections; the person then signs in with
 * Microsoft. Anyone who signs in without rights also appears in the list so
 * the owner can grant access.
 */
@RestController
@RequestMapping(value = "/api/portal/users", produces = MediaType.APPLICATION_JSON_VALUE)
public class UserController {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private final Db db;

    public UserController(Db db) {
        this.db = db;
    }

    /** 25 accounts per page (26 rows are returned when another page exists), newest first. */
    @GetMapping
    public String list(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "") String search) {
        return db.json(CurrentUser.required().id(), Db.jsonArray("select * from public.list_portal_users(?, ?)"), page, search);
    }

    public record AccessRequest(Boolean active, Boolean stops, Boolean database, Boolean feedback,
                                Boolean feedbackSettings, Boolean replyFeedback) {}

    public record CreateRequest(String email, Boolean active, Boolean stops, Boolean database, Boolean feedback,
                                Boolean feedbackSettings, Boolean replyFeedback) {}

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> create(@RequestBody CreateRequest r) {
        if (r == null) throw ApiException.badRequest("Enter a valid email address.");
        String email = readEmail(r.email());
        AccessRequest access = new AccessRequest(r.active(), r.stops(), r.database(), r.feedback(), r.feedbackSettings(), r.replyFeedback());
        validate(access);
        UUID id = db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "users");
            UUID created;
            try {
                created = jdbc.queryForObject("insert into auth.users(email) values (?) returning id", UUID.class, email);
            } catch (DuplicateKeyException ex) {
                throw new ApiException(HttpStatus.CONFLICT, "An account with this email address already exists.");
            }
            Db.call(jdbc, "select public.record_portal_user_event(?, 'account_created')", created);
            setAccess(jdbc, created, access);
            return created;
        });
        return Map.of("success", true, "userId", id);
    }

    @PutMapping(value = "/{userId}/access", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> access(@PathVariable UUID userId, @RequestBody AccessRequest r) {
        validate(r);
        db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "users");
            setAccess(jdbc, userId, r);
            return null;
        });
        return Map.of("success", true);
    }

    public record EmailRequest(String email) {}

    /**
     * Changes the Microsoft e-mail of an account (replaces "change credentials").
     * The old Microsoft identity is unlinked and the account's sessions end.
     */
    @PutMapping(value = "/{userId}/email", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> email(@PathVariable UUID userId, @RequestBody EmailRequest r) {
        String email = readEmail(r == null ? null : r.email());
        db.as(CurrentUser.required().id(), jdbc -> {
            AccessService.require(jdbc, "users");
            if (userId.equals(jdbc.queryForObject("select public.portal_owner_user_id()", UUID.class))) {
                throw ApiException.badRequest("The owner account is set in the backend configuration (app.portal.owner-email).");
            }
            Db.call(jdbc, "select public.record_portal_user_event(?, 'credentials_update_requested')", userId);
            int changed;
            try {
                changed = jdbc.update("""
                        update auth.users set email = ?, entra_object_id = case when lower(email) = lower(?) then entra_object_id end,
                          entra_tenant_id = case when lower(email) = lower(?) then entra_tenant_id end where id = ?""", email, email, email, userId);
            } catch (DuplicateKeyException ex) {
                throw new ApiException(HttpStatus.CONFLICT, "An account with this email address already exists.");
            }
            if (changed != 1) throw ApiException.notFound("User not found");
            jdbc.update("delete from public.app_sessions where user_id = ?", userId);
            Db.call(jdbc, "select public.record_portal_user_event(?, 'credentials_updated')", userId);
            return null;
        });
        return Map.of("success", true);
    }

    private static void setAccess(JdbcTemplate jdbc, UUID userId, AccessRequest r) {
        boolean feedback = Boolean.TRUE.equals(r.feedback());
        Db.call(jdbc, "select public.set_portal_user_access(?, ?, ?, ?, ?, ?, ?)", userId, Boolean.TRUE.equals(r.active()),
                Boolean.TRUE.equals(r.stops()), Boolean.TRUE.equals(r.database()), feedback,
                Boolean.TRUE.equals(r.feedbackSettings()), feedback && Boolean.TRUE.equals(r.replyFeedback()));
    }

    private static void validate(AccessRequest r) {
        if (r == null) throw ApiException.badRequest("All access settings are required");
        boolean any = Boolean.TRUE.equals(r.stops()) || Boolean.TRUE.equals(r.database()) || Boolean.TRUE.equals(r.feedback())
                || Boolean.TRUE.equals(r.feedbackSettings());
        if (Boolean.TRUE.equals(r.active()) && !any) throw ApiException.badRequest("Choose at least one section for an active account.");
    }

    private static String readEmail(String value) {
        String email = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (email.length() > 320 || !EMAIL.matcher(email).matches()) throw ApiException.badRequest("Enter a valid email address.");
        return email;
    }
}
