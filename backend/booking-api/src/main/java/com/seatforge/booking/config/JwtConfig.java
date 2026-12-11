package com.seatforge.booking.config;

import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.WeakKeyException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import javax.crypto.SecretKey;
import java.util.Base64;

@Configuration
public class JwtConfig {

    private static final Logger log = LoggerFactory.getLogger(JwtConfig.class);

    /**
     * HS256 requires a key of at least 256 bits (32 bytes).
     * See RFC 7518, Section 3.2.
     */
    private static final int MIN_KEY_BYTES = 32;

    private static final String GENERATE_HINT = "Generate one with: openssl rand -base64 48";

    @Bean
    public SecretKey jwtSigningKey(
            @Value("${seatforge.jwt.secret}") String secret) {

        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "seatforge.jwt.secret is not set. Set SEATFORGE_JWT_SECRET to a "
                            + "Base64-encoded random value of at least 32 bytes. " + GENERATE_HINT);
        }

        // The dev fallback is intentionally invalid so production cannot run on it.
        if (secret.equals("dev-secret-change-me")) {
            throw new IllegalStateException(
                    "The default JWT secret 'dev-secret-change-me' is not allowed. "
                            + "Set SEATFORGE_JWT_SECRET to a Base64-encoded random value of at least 32 bytes. "
                            + GENERATE_HINT);
        }

        // Strict standard-alphabet Base64. JJWT's own decoder silently skips illegal
        // characters, which would let a passphrase with spaces or punctuation decode into
        // "valid" key bytes, so it is deliberately not used here.
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(secret);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "seatforge.jwt.secret must be Base64-encoded random bytes "
                            + "(standard alphabet, no spaces or line breaks). " + GENERATE_HINT, e);
        }

        if (keyBytes.length < MIN_KEY_BYTES) {
            throw new IllegalStateException(String.format(
                    "JWT secret is too short: %d bytes. HS256 requires at least %d bytes. %s",
                    keyBytes.length, MIN_KEY_BYTES, GENERATE_HINT));
        }

        try {
            SecretKey key = Keys.hmacShaKeyFor(keyBytes);
            log.info("JWT signing key initialized successfully ({} bytes)", keyBytes.length);
            return key;
        } catch (WeakKeyException e) {
            throw new IllegalStateException(
                    "JWT secret is rejected by JJWT: " + e.getMessage(), e);
        }
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}