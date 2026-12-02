package io.github.simmonsep.smartlink.repository;

import io.github.simmonsep.smartlink.entity.ClickEvent;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ClickEventRepository extends JpaRepository<ClickEvent, Long> {

    long countByUrlId(Long urlId);

    @Query(
        value = "SELECT CAST(clicked_at AS date) AS day, COUNT(*) AS count "
            + "FROM click_events WHERE url_id = :urlId AND clicked_at >= :since "
            + "GROUP BY day ORDER BY day",
        nativeQuery = true
    )
    List<DailyClickCount> countByDaySince(@Param("urlId") Long urlId, @Param("since") Instant since);

    @Query(
        value = "SELECT COALESCE(referrer, 'direct') AS referrer, COUNT(*) AS count "
            + "FROM click_events WHERE url_id = :urlId "
            + "GROUP BY COALESCE(referrer, 'direct') ORDER BY count DESC LIMIT 5",
        nativeQuery = true
    )
    List<ReferrerCount> topReferrers(@Param("urlId") Long urlId);

    @Query(
        value = "SELECT COUNT(*) FROM click_events "
            + "WHERE url_id = :urlId AND clicked_at >= :from AND clicked_at < :to",
        nativeQuery = true
    )
    long countBetween(@Param("urlId") Long urlId, @Param("from") Instant from, @Param("to") Instant to);

    @Query(
        value = "SELECT date_trunc(CAST(:unit AS text), clicked_at AT TIME ZONE 'UTC') AS bucket, "
            + "COUNT(*) AS count FROM click_events "
            + "WHERE url_id = :urlId AND clicked_at >= :from AND clicked_at < :to "
            + "GROUP BY 1 ORDER BY 1",
        nativeQuery = true
    )
    List<BucketCount> countBuckets(
        @Param("urlId") Long urlId,
        @Param("unit") String unit,
        @Param("from") Instant from,
        @Param("to") Instant to
    );

    interface BucketCount {
        LocalDateTime getBucket();

        Long getCount();
    }

    interface DailyClickCount {
        LocalDate getDay();

        Long getCount();
    }

    interface ReferrerCount {
        String getReferrer();

        Long getCount();
    }
}
