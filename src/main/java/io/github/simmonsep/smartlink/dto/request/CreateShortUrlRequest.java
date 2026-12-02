package io.github.simmonsep.smartlink.dto.request;

import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;

/**
 * Creation request.
 *
 * <p>{@code longUrl} keeps a cheap pattern check for an early {@code 400}; the authoritative scheme and
 * host validation is performed by {@code UrlValidator} in the service layer (Bean Validation's
 * {@code @URL} accepted {@code ftp://} and is therefore not used).</p>
 */
public record CreateShortUrlRequest(
    @NotBlank
    @Size(max = 2048)
    @Pattern(regexp = "^https?://.+$", message = "must be an absolute http or https URL")
    String longUrl,
    @Size(min = 4, max = 20) @Pattern(regexp = "^[a-zA-Z0-9_-]+$") String customAlias,
    @Future Instant expiresAt
) {
}
