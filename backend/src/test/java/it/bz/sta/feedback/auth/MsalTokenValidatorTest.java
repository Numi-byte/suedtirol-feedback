package it.bz.sta.feedback.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import it.bz.sta.feedback.config.AppProperties;
import it.bz.sta.feedback.web.ApiException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MsalTokenValidatorTest {
    static final String TENANT = "11111111-2222-3333-4444-555555555555";
    static final String CLIENT = "client-app-id";
    static RSAKey key;
    static RSAKey otherKey;

    @BeforeAll
    static void keys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        otherKey = new RSAKeyGenerator(2048).keyID("k1").generate();
    }

    /** Uses our test key instead of downloading Microsoft's published keys. */
    static MsalTokenValidator validator(List<String> tenants) {
        AppProperties props = new AppProperties(null, new AppProperties.Msal(CLIENT, tenants, "https://login.microsoftonline.com"),
                null, null, null, null);
        return new MsalTokenValidator(new ObjectMapper(), props) {
            @Override
            JwtDecoder decoderFor(String tid) {
                try {
                    NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build();
                    decoder.setJwtValidator(validatorFor("https://login.microsoftonline.com/" + tid + "/v2.0"));
                    return decoder;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    static String token(RSAKey signer, String tenant, String audience, Instant expires, String issuerTenant) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer("https://login.microsoftonline.com/" + issuerTenant + "/v2.0")
                .audience(audience).subject("sub").expirationTime(Date.from(expires)).issueTime(new Date())
                .claim("tid", tenant).claim("oid", "object-1").claim("preferred_username", "Numair.Ahmed@sta.bz.it").claim("name", "Numair Ahmed")
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), claims);
        jwt.sign(new RSASSASigner(signer));
        return jwt.serialize();
    }

    @Test
    void acceptsValidTokenAndReadsEmail() throws Exception {
        Jwt jwt = validator(List.of(TENANT)).validate(token(key, TENANT, CLIENT, Instant.now().plusSeconds(600), TENANT));
        assertThat(UserDirectory.emailFrom(jwt)).isEqualTo("Numair.Ahmed@sta.bz.it");
        assertThat(jwt.getClaimAsString("oid")).isEqualTo("object-1");
    }

    @Test
    void rejectsOtherAudience() throws Exception {
        String t = token(key, TENANT, "someone-else", Instant.now().plusSeconds(600), TENANT);
        assertThatThrownBy(() -> validator(List.of(TENANT)).validate(t)).isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsTenantNotAllowed() throws Exception {
        String t = token(key, "99999999-0000-0000-0000-000000000000", CLIENT, Instant.now().plusSeconds(600), "99999999-0000-0000-0000-000000000000");
        assertThatThrownBy(() -> validator(List.of(TENANT)).validate(t)).hasMessageContaining("tenant");
        assertThatThrownBy(() -> validator(List.of()).validate(token(key, TENANT, CLIENT, Instant.now().plusSeconds(600), TENANT)))
                .hasMessageContaining("tenant");
    }

    @Test
    void rejectsIssuerOfAnotherTenant() throws Exception {
        String t = token(key, TENANT, CLIENT, Instant.now().plusSeconds(600), "99999999-0000-0000-0000-000000000000");
        assertThatThrownBy(() -> validator(List.of(TENANT)).validate(t)).hasMessageContaining("invalid token");
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        String t = token(key, TENANT, CLIENT, Instant.now().minusSeconds(3600), TENANT);
        assertThatThrownBy(() -> validator(List.of(TENANT)).validate(t)).hasMessageContaining("invalid token");
    }

    @Test
    void rejectsForgedSignature() throws Exception {
        String t = token(otherKey, TENANT, CLIENT, Instant.now().plusSeconds(600), TENANT);
        assertThatThrownBy(() -> validator(List.of(TENANT)).validate(t)).hasMessageContaining("invalid token");
    }

    @Test
    void rejectsGarbage() {
        assertThatThrownBy(() -> validator(List.of(TENANT)).validate("not-a-jwt")).hasMessageContaining("malformed");
        assertThatThrownBy(() -> validator(List.of(TENANT)).validate("")).hasMessageContaining("missing");
    }
}
