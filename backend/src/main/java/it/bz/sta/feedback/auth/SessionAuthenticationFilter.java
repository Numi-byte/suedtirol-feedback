package it.bz.sta.feedback.auth;

import it.bz.sta.feedback.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/**
 * Authenticates a request from the session cookie (browser) or from
 * {@code Authorization: Bearer <session token>} (the Next.js portal server).
 * Cookie-authenticated state-changing requests must come from an allowed
 * Origin, which protects them against cross-site request forgery.
 */
@Component
public class SessionAuthenticationFilter extends OncePerRequestFilter {
    private final SessionService sessions;
    private final UserDirectory users;
    private final AppProperties properties;

    public SessionAuthenticationFilter(SessionService sessions, UserDirectory users, AppProperties properties) {
        this.sessions = sessions;
        this.users = users;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String bearer = bearerToken(request);
        String cookie = cookieValue(request, properties.session().cookieName());
        String token = bearer != null ? bearer : cookie;
        if (bearer == null && cookie != null && !isSafe(request.getMethod()) && !originAllowed(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"Request origin not allowed.\"}");
            return;
        }
        if (token != null) {
            UUID userId = sessions.resolve(token);
            PortalUser user = userId == null ? null : users.find(userId);
            if (user != null) {
                var authentication = new UsernamePasswordAuthenticationToken(user, null, List.of(new SimpleGrantedAuthority("ROLE_PORTAL_USER")));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            }
        }
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    public static String bearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String token = header.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    public static String cookieValue(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) if (name.equals(cookie.getName())) return cookie.getValue();
        return null;
    }

    private static boolean isSafe(String method) {
        return "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);
    }

    private boolean originAllowed(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null) return false;
        List<String> allowed = properties.cors().allowedOrigins() == null ? List.of() : properties.cors().allowedOrigins();
        return allowed.stream().map(String::trim).anyMatch(origin::equalsIgnoreCase);
    }
}
