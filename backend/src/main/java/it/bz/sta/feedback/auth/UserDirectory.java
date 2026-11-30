package it.bz.sta.feedback.auth;

import it.bz.sta.feedback.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Maps a Microsoft identity to an account in {@code auth.users}. Accounts are
 * matched by e-mail (case-insensitive), so users migrated from Supabase — and
 * accounts the owner registers in advance — keep their id and permissions on
 * their first Microsoft sign-in. After that the Entra object id is bound to the
 * account and must match on later sign-ins.
 */
@Service
public class UserDirectory {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private final JdbcTemplate jdbc;

    public UserDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static String emailFrom(Jwt jwt) {
        for (String claim : List.of("email", "preferred_username", "upn")) {
            Object value = jwt.getClaims().get(claim);
            if (value instanceof String text && EMAIL.matcher(text.trim()).matches()) return text.trim();
        }
        return null;
    }

    @Transactional
    public PortalUser signIn(Jwt jwt) {
        String email = emailFrom(jwt);
        String tenant = jwt.getClaimAsString("tid");
        String objectId = jwt.getClaimAsString("oid");
        String name = jwt.getClaimAsString("name");
        if (email == null || email.length() > 320) throw ApiException.unauthorized("The Microsoft account has no usable e-mail address.");
        if (objectId == null || tenant == null) throw ApiException.unauthorized("token missing identity");

        List<UserRow> byIdentity = jdbc.query(
                "select id, email, entra_object_id, entra_tenant_id from auth.users where entra_tenant_id = ? and entra_object_id = ? for update",
                UserRow.MAPPER, tenant, objectId);
        UserRow user = byIdentity.isEmpty() ? null : byIdentity.getFirst();
        if (user == null) {
            List<UserRow> byEmail = jdbc.query(
                    "select id, email, entra_object_id, entra_tenant_id from auth.users where lower(email) = lower(?) for update",
                    UserRow.MAPPER, email);
            user = byEmail.isEmpty() ? null : byEmail.getFirst();
            if (user != null && user.objectId() != null) {
                // The e-mail now belongs to a different Microsoft identity than the one bound before.
                throw ApiException.forbidden("This account is linked to a different Microsoft identity. Ask the portal owner for help.");
            }
        }
        if (user == null) {
            try {
                UUID id = jdbc.queryForObject("""
                        insert into auth.users(email, display_name, entra_object_id, entra_tenant_id, last_sign_in_at)
                        values (?, ?, ?, ?, now()) returning id""", UUID.class, email.toLowerCase(Locale.ROOT), name, objectId, tenant);
                return new PortalUser(id, email.toLowerCase(Locale.ROOT), name);
            } catch (DuplicateKeyException race) {
                throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "Sign-in conflicted with another sign-in. Please retry.");
            }
        }
        jdbc.update("""
                update auth.users set entra_object_id = ?, entra_tenant_id = ?, display_name = coalesce(?, display_name),
                  last_sign_in_at = now() where id = ?""", objectId, tenant, name, user.id());
        return new PortalUser(user.id(), user.email(), name);
    }

    public PortalUser find(UUID id) {
        List<PortalUser> users = jdbc.query("select id, email, display_name from auth.users where id = ?",
                (rs, n) -> new PortalUser(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("display_name")), id);
        return users.isEmpty() ? null : users.getFirst();
    }

    record UserRow(UUID id, String email, String objectId, String tenantId) {
        static final org.springframework.jdbc.core.RowMapper<UserRow> MAPPER = (rs, n) ->
                new UserRow(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("entra_object_id"), rs.getString("entra_tenant_id"));
    }
}
