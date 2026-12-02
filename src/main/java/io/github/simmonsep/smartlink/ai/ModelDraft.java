package io.github.simmonsep.smartlink.ai;

import java.util.List;

/**
 * Raw model output before validation. Every cited id must exist in the server evidence list.
 */
public record ModelDraft(
    String summary,
    List<Finding> findings,
    List<String> limitations,
    List<String> evidenceIds
) {

    public record Finding(String text, List<String> evidenceIds) {
    }
}
