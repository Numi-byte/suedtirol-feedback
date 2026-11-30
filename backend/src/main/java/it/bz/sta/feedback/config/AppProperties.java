package it.bz.sta.feedback.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/** All deployment settings, bound from application.properties / environment variables. */
@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Portal portal,
        Msal msal,
        Session session,
        Cors cors,
        S3 s3,
        RateLimit rateLimit
) {
    /** The account with every right (manages users). Identified by its Microsoft e-mail. */
    public record Portal(String ownerEmail) {}

    /**
     * Microsoft Entra ID app registration used by the portal's MSAL sign-in.
     * Tokens must be issued for {@code clientId} by one of {@code allowedTenantIds}.
     */
    public record Msal(String clientId, List<String> allowedTenantIds, String authorityHost) {}

    public record Session(String cookieName, Duration ttl, boolean cookieSecure, String cookieSameSite, String cookieDomain) {}

    public record Cors(List<String> allowedOrigins) {}

    /**
     * Feedback photos. On AWS leave both endpoints empty and grant the task role access to the bucket.
     * publicEndpoint (local development only) is the address browsers use for signed photo links.
     */
    public record S3(String bucket, String region, String endpoint, String publicEndpoint, String keyPrefix, boolean pathStyle, Duration presignTtl) {}

    public record RateLimit(int feedbackPerWindow, Duration window) {}
}
