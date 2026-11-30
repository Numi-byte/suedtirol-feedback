package it.bz.sta.feedback.web;

import jakarta.servlet.http.HttpServletRequest;

public final class ClientAddress {
    private ClientAddress() {}

    /** Behind an AWS load balancer the client is the first X-Forwarded-For entry. */
    public static String of(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        return request.getRemoteAddr();
    }
}
