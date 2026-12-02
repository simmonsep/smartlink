package io.github.simmonsep.smartlink.stats;

import io.github.simmonsep.smartlink.exception.InvalidRequestException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * Bucket size of the trend series. Buckets are aligned to UTC boundaries so that two callers with
 * different offsets still see the same buckets.
 */
public enum Granularity {

    HOUR("hour", Duration.ofHours(1)),
    DAY("day", Duration.ofDays(1));

    private final String sqlUnit;
    private final Duration step;

    Granularity(String sqlUnit, Duration step) {
        this.sqlUnit = sqlUnit;
        this.step = step;
    }

    public String sqlUnit() {
        return sqlUnit;
    }

    public Duration step() {
        return step;
    }

    public Instant alignStart(Instant instant) {
        return switch (this) {
            case HOUR -> instant.truncatedTo(ChronoUnit.HOURS);
            case DAY -> Instant.ofEpochSecond(Math.floorDiv(instant.getEpochSecond(), 86_400L) * 86_400L);
        };
    }

    public static Granularity parse(String value) {
        if (value == null || value.isBlank()) {
            return HOUR;
        }
        try {
            return Granularity.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new InvalidRequestException("granularity must be HOUR or DAY");
        }
    }
}
