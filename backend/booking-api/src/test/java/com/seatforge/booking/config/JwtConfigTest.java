package com.seatforge.booking.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.SecretKey;
import java.security.SecureRandom;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtConfigTest {

    private final JwtConfig config = new JwtConfig();

    private static String randomBase64(int bytes) {
        byte[] random = new byte[bytes];
        new SecureRandom().nextBytes(random);
        return Base64.getEncoder().encodeToString(random);
    }

    @Test
    void acceptsABase64SecretOfAtLeast32Bytes() {
        SecretKey key = config.jwtSigningKey(randomBase64(48));

        assertThat(key.getEncoded()).hasSize(48);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // application-dev.yml
            "dGhpcy1pcy1hLWRldi1vbmx5LXNlY3JldC1mb3Itc2VhdGZvcmdlLXRlc3RpbmctcHVycG9zZXM=",
            // src/test/resources/application.properties
            "dGVzdC1vbmx5LXNlY3JldC1mb3Itc2VhdGZvcmdlLXVuaXQtdGVzdHMtMzJieXRlcw=="
    })
    void acceptsTheCheckedInDevAndTestSecrets(String secret) {
        assertThat(config.jwtSigningKey(secret).getEncoded().length).isGreaterThanOrEqualTo(32);
    }

    @Test
    void rejectsAMissingSecret() {
        assertThatThrownBy(() -> config.jwtSigningKey(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not set");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void rejectsABlankSecret(String blank) {
        assertThatThrownBy(() -> config.jwtSigningKey(blank))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not set");
    }

    @Test
    void rejectsTheDocumentedDevFallback() {
        assertThatThrownBy(() -> config.jwtSigningKey("dev-secret-change-me"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dev-secret-change-me");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "hunter2!",
            "this-is-a-long-passphrase-but-not-base64!!!!!!!!",
            "correct horse battery staple correct horse battery staple!"
    })
    void rejectsASecretThatIsNotStrictBase64(String passphrase) {
        assertThatThrownBy(() -> config.jwtSigningKey(passphrase))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Base64");
    }

    @Test
    void rejectsABase64SecretThatIsTooShort() {
        assertThatThrownBy(() -> config.jwtSigningKey(randomBase64(16)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("too short");
    }
}