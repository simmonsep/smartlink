package io.github.simmonsep.smartlink.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.simmonsep.smartlink.exception.InvalidUrlException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UrlValidatorTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "https://example.com",
        "http://example.com/a/b?c=d#e",
        "https://sub.example.com:8443/path"
    })
    void acceptsAbsoluteHttpUrls(String candidate) {
        assertThat(UrlValidator.requireAbsoluteHttpUrl(candidate)).isNotBlank();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ftp://example.com/file",
        "javascript:alert(1)",
        "file:///etc/passwd",
        "//example.com/no-scheme",
        "example.com/no-scheme",
        "https://",
        "http:///missing-host"
    })
    void rejectsEverythingElse(String candidate) {
        assertThatThrownBy(() -> UrlValidator.requireAbsoluteHttpUrl(candidate))
            .isInstanceOf(InvalidUrlException.class);
    }

    @Test
    void rejectsCredentialsInUrl() {
        assertThatThrownBy(() -> UrlValidator.requireAbsoluteHttpUrl("https://user:pass@example.com/x"))
            .isInstanceOf(InvalidUrlException.class)
            .hasMessageContaining("credentials");
    }

    @Test
    void rejectsOverlongUrl() {
        String longUrl = "https://example.com/" + "a".repeat(2100);

        assertThatThrownBy(() -> UrlValidator.requireAbsoluteHttpUrl(longUrl))
            .isInstanceOf(InvalidUrlException.class)
            .hasMessageContaining("2048");
    }
}
