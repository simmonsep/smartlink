package io.github.simmonsep.smartlink.dto.response;

public record AuthResponse(
    String accessToken,
    String tokenType,
    long expiresInSeconds
) {
}
