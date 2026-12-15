package it.bz.sta.feedback.auth;

import it.bz.sta.feedback.web.ApiException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

public final class CurrentUser {
    private CurrentUser() {}

    public static PortalUser optional() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof PortalUser user ? user : null;
    }

    public static PortalUser required() {
        PortalUser user = optional();
        if (user == null) throw ApiException.unauthorized("Sign in required.");
        return user;
    }
}
