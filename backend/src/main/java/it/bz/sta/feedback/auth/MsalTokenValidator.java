package it.bz.sta.feedback.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.bz.sta.feedback.config.AppProperties;
import it.bz.sta.feedback.web.ApiException;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Validates the Microsoft Entra ID token obtained by the portal through MSAL
 * (authorization code + PKCE), following the lost-and-found backend: the token's
 * signature is checked against the tenant's published keys, plus issuer,
 * expiry, audience (= our app registration) and an allow-list of tenants.
 */
@Service
public class MsalTokenValidator {
    private final ObjectMapper objectMapper;
    private final AppProperties.Msal settings;
    private final ConcurrentMap<String, JwtDecoder> decoderByTenant = new ConcurrentHashMap<>();

    public MsalTokenValidator(ObjectMapper objectMapper, AppProperties properties) {
        this.objectMapper = objectMapper;
        this.settings = properties.msal();
    }

    public Jwt validate(String token) {
        if (token == null || token.isBlank() || token.length() > 16_384) throw ApiException.unauthorized("missing token");
        if (settings.clientId() == null || settings.clientId().isBlank()) {
            throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Microsoft sign-in is not configured.");
        }
        String tid = asString(decodePayload(token).get("tid"));
        if (tid == null || !tenantAllowed(tid)) throw ApiException.unauthorized("tenant not allowed");
        try {
            return decoderFor(tid).decode(token);
        } catch (JwtException ex) {
            throw ApiException.unauthorized("invalid token");
        }
    }

    boolean tenantAllowed(String tid) {
        List<String> allowed = settings.allowedTenantIds() == null ? List.of() : settings.allowedTenantIds();
        return allowed.stream().map(String::trim).filter(s -> !s.isBlank()).anyMatch(tid::equalsIgnoreCase);
    }

    /** Package-private so tests can supply a decoder with their own keys. */
    JwtDecoder decoderFor(String tid) {
        return decoderByTenant.computeIfAbsent(tid.toLowerCase(Locale.ROOT), key -> {
            String host = settings.authorityHost() == null || settings.authorityHost().isBlank()
                    ? "https://login.microsoftonline.com" : settings.authorityHost().replaceAll("/+$", "");
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(host + "/" + key + "/discovery/v2.0/keys").build();
            decoder.setJwtValidator(validatorFor(host + "/" + key + "/v2.0"));
            return decoder;
        });
    }

    OAuth2TokenValidator<Jwt> validatorFor(String issuer) {
        OAuth2TokenValidator<Jwt> audience = jwt -> jwt.getAudience() != null && jwt.getAudience().contains(settings.clientId())
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "invalid audience", null));
        return new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer), audience);
    }

    private Map<String, Object> decodePayload(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) throw ApiException.unauthorized("malformed token");
            return objectMapper.readValue(Base64.getUrlDecoder().decode(parts[1]), new TypeReference<>() {});
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unauthorized("malformed token");
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
