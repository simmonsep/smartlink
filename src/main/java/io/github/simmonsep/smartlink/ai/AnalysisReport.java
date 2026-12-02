package io.github.simmonsep.smartlink.ai;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Analysis contract returned by {@code POST /api/ai/analysis}.
 *
 * <p>{@code status} is one of {@code SUCCESS}, {@code INSUFFICIENT_DATA}, {@code MODEL_UNAVAILABLE},
 * {@code MODEL_TIMEOUT} or {@code INVALID_MODEL_OUTPUT}. {@code facts} and {@code evidence} are always
 * present when they could be computed, even if the model failed.</p>
 */
public record AnalysisReport(
    String status,
    String summary,
    List<Finding> findings,
    List<EvidenceItem> evidence,
    List<String> limitations,
    Map<String, Object> facts,
    ModelInfo model,
    Window window
) {

    public record Finding(String text, List<String> evidenceIds) {
    }

    public record ModelInfo(String provider, String modelId, long latencyMs) {
    }

    public record Window(String shortKey, Instant from, Instant to, String granularity) {
    }
}
