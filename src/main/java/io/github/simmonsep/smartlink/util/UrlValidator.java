package io.github.simmonsep.smartlink.util;

import io.github.simmonsep.smartlink.exception.InvalidUrlException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Target URL validation shared by the HTTP entry point and by the service layer.
 *
 * <p>Bean Validation's {@code @URL} accepts any scheme (it let {@code ftp://} through in the baseline
 * audit), so the authoritative check lives here: absolute URL, {@code http}/{@code https} only, a
 * non-empty host, no embedded credentials, within the column limit.</p>
 */
public final class UrlValidator {

    private static final int MAX_LENGTH = 2048;

    private UrlValidator() {
    }

    public static String requireAbsoluteHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new InvalidUrlException("longUrl is required");
        }
        String candidate = rawUrl.trim();
        if (candidate.length() > MAX_LENGTH) {
            throw new InvalidUrlException("longUrl must be at most " + MAX_LENGTH + " characters");
        }

        URI uri;
        try {
            uri = new URI(candidate);
        } catch (URISyntaxException ex) {
            throw new InvalidUrlException("longUrl is not a valid URI");
        }

        if (!uri.isAbsolute()) {
            throw new InvalidUrlException("longUrl must be an absolute URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new InvalidUrlException("only http and https URLs are supported");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new InvalidUrlException("longUrl must contain a host");
        }
        if (uri.getUserInfo() != null) {
            throw new InvalidUrlException("longUrl must not contain credentials");
        }
        return uri.toString();
    }
}
