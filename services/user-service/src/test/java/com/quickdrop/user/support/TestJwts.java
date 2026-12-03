package com.quickdrop.user.support;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * Signs real RS256 tokens shaped like Keycloak's, with a key made for the test run.
 * The service checks signature, expiry and issuer exactly as in production, without a running Keycloak.
 */
public final class TestJwts {

    public static final String ISSUER = "http://localhost:8081/realms/quickdrop";
    private static final RSAKey KEY = generateKey();
    private static final RSAKey OTHER_KEY = generateKey();

    private TestJwts() {
    }

    public static String token(String subject, String email, String name, String... roles) {
        return sign(KEY, claims(subject, email, name, ISSUER, Instant.now().plus(Duration.ofMinutes(5)), roles));
    }

    public static String expiredToken(String subject, String email) {
        return sign(KEY, claims(subject, email, "Expired", ISSUER, Instant.now().minus(Duration.ofMinutes(10)), "CUSTOMER"));
    }

    public static String tokenFromWrongIssuer(String subject, String email) {
        return sign(KEY, claims(subject, email, "Wrong", "http://evil.example/realms/quickdrop",
                Instant.now().plus(Duration.ofMinutes(5)), "ADMIN"));
    }

    public static String tokenSignedWithUnknownKey(String subject, String email) {
        return sign(OTHER_KEY, claims(subject, email, "Forged", ISSUER, Instant.now().plus(Duration.ofMinutes(5)), "ADMIN"));
    }

    private static JWTClaimsSet claims(String subject, String email, String name, String issuer,
                                       Instant expiresAt, String... roles) {
        return new JWTClaimsSet.Builder()
                .subject(subject)
                .issuer(issuer)
                .issueTime(Date.from(expiresAt.minus(Duration.ofMinutes(5))))
                .expirationTime(Date.from(expiresAt))
                .claim("email", email)
                .claim("name", name)
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .build();
    }

    private static String sign(RSAKey key, JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey generateKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Replaces the JWKS-based decoder with one that trusts the test key, keeping the issuer check. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {

        @Bean
        @Primary
        JwtDecoder testJwtDecoder() throws JOSEException {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(KEY.toRSAPublicKey()).build();
            decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
            return decoder;
        }
    }
}
