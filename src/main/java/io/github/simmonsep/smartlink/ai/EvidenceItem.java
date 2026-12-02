package io.github.simmonsep.smartlink.ai;

import java.util.Map;

/**
 * One server-generated fact. The model may cite {@code id} but never produces the numbers.
 */
public record EvidenceItem(String id, String kind, String description, Map<String, Object> data) {
}
