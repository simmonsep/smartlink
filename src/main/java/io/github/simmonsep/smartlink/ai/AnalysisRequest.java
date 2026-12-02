package io.github.simmonsep.smartlink.ai;

import java.time.Instant;

/**
 * Analysis request. {@code shortKey} follows the project contract; internally it is the short code.
 */
public record AnalysisRequest(String shortKey, Instant from, Instant to, String question) {
}
