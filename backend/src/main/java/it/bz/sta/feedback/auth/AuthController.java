package it.bz.sta.feedback.auth;

import it.bz.sta.feedback.config.AppProperties;
import it.bz.sta.feedback.portal.AccessService;
import it.bz.sta.feedback.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Microsoft sign-in, replacing Supabase's e-mail/password login. The portal
 * runs the MSAL authorization-code + PKCE flow and posts the resulting ID token
 * here; the backend validates it and opens a session. As before, an account
 * without any portal rights is not signed in.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    public record ExchangeRequest(String idToken, String accessToken) {}

    private final MsalTokenValidator validator;
    private final UserDirectory users;
    private final SessionService sessions;
    private final AccessService access;
    private final AppProperties properties;

    public AuthController(MsalTokenValidator validator, UserDirectory users, SessionService sessions,
                          AccessService access, AppProperties properties) {
        this.validator = validator;
        this.users = users;
        this.sessions = sessions;
        this.access = access;
        this.properties = properties;
    }

    @PostMapping("/msal/exchange")
    public Map<String, Object> exchange(@RequestBody ExchangeRequest request, HttpServletRequest http, HttpServletResponse response) {
        String token = request == null ? null : (request.idToken() != null && !request.idToken().isBlank() ? request.idToken() : request.accessToken());
        Jwt jwt = validator.validate(token);
        PortalUser user = users.signIn(jwt);
        Map<String, Boolean> rights = access.access(user.id());
        if (!rights.containsValue(Boolean.TRUE)) {
            throw ApiException.forbidden("This Microsoft account has no access to the portal. Ask the portal owner to grant access.");
        }
        SessionService.Created session = sessions.create(user.id(), http.getHeader("User-Agent"));
        writeCookie(response, session.token(), properties.session().ttl());
        Map<String, Object> body = sessionBody(user, rights);
        body.put("sessionToken", session.token());
        body.put("expiresAt", session.expiresAt().toString());
        return body;
    }

    @GetMapping("/session")
    public Map<String, Object> session() {
        PortalUser user = CurrentUser.optional();
        if (user == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("authenticated", false);
            return body;
        }
        return sessionBody(user, access.access(user.id()));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        String token = SessionAuthenticationFilter.bearerToken(request);
        if (token == null) token = SessionAuthenticationFilter.cookieValue(request, properties.session().cookieName());
        sessions.revoke(token);
        writeCookie(response, "", Duration.ZERO);
        return ResponseEntity.noContent().build();
    }

    private Map<String, Object> sessionBody(PortalUser user, Map<String, Boolean> rights) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authenticated", true);
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("id", user.id());
        u.put("email", user.email());
        u.put("name", user.displayName());
        body.put("user", u);
        body.put("access", rights);
        body.put("serverTime", Instant.now().toString());
        return body;
    }

    private void writeCookie(HttpServletResponse response, String value, Duration maxAge) {
        AppProperties.Session s = properties.session();
        ResponseCookie.ResponseCookieBuilder cookie = ResponseCookie.from(s.cookieName(), value)
                .httpOnly(true).secure(s.cookieSecure()).path("/").maxAge(maxAge).sameSite(s.cookieSameSite());
        if (s.cookieDomain() != null && !s.cookieDomain().isBlank()) cookie.domain(s.cookieDomain());
        response.addHeader("Set-Cookie", cookie.build().toString());
    }
}
