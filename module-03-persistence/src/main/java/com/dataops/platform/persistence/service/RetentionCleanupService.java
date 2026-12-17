package com.dataops.platform.persistence.service;

import com.dataops.platform.persistence.repository.jpa.JpaRecordRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Time-based retention policy for {@code persisted_record}.
 *
 * <h3>Safety</h3>
 * Retention is <b>disabled by default</b>: {@code app.retention.days} defaults
 * to {@code 0}, and any non-positive value makes {@link #purgeExpiredRecords()}
 * a no-op. This guarantees that enabling the feature is an explicit operational
 * decision and that existing data (and the test suite) is never unexpectedly
 * deleted.
 *
 * <p>When enabled ({@code app.retention.days > 0}), an hourly job deletes rows
 * whose {@code ingested_at} is strictly older than
 * {@code now(UTC) - retentionDays}. The deletion runs as one bulk SQL statement
 * and evicts every read cache that could still expose a purged row. The number
 * of deleted rows is logged and added to the Micrometer counter
 * {@code dataops.records.retention.purged} (exported to Prometheus as
 * {@code dataops_records_retention_purged_total}).
 */
@Slf4j
@Service
public class RetentionCleanupService {

    static final String PURGED_COUNTER = "dataops.records.retention.purged";

    private final JpaRecordRepository jpaRecordRepository;

    /** Days of history to keep; {@code <= 0} disables the purge. */
    @Value("${app.retention.days:0}")
    private int retentionDays = 0;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    public RetentionCleanupService(JpaRecordRepository jpaRecordRepository) {
        this.jpaRecordRepository = jpaRecordRepository;
    }

    /**
     * Deletes records older than the configured retention window.
     *
     * @return number of rows deleted; {@code 0} when retention is disabled or
     *         nothing was old enough
     */
    @Scheduled(cron = "${app.retention.cron:0 0 * * * *}")
    @Transactional
    @Caching(evict = {
            @CacheEvict(cacheNames = "records-by-source", allEntries = true),
            @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    })
    public int purgeExpiredRecords() {
        if (retentionDays <= 0) {
            log.debug("Retention disabled (app.retention.days={}); skipping purge", retentionDays);
            return 0;
        }

        LocalDateTime cutoff = LocalDateTime.now(ZoneOffset.UTC).minusDays(retentionDays);
        int deleted = jpaRecordRepository.deleteByIngestedAtBefore(cutoff);
        if (deleted == 0) {
            log.debug("Retention purge found no records older than {}", cutoff);
            return 0;
        }

        log.info("Retention purge deleted {} record(s) ingested before {} (retentionDays={})",
                deleted, cutoff, retentionDays);
        incrementPurged(deleted);
        return deleted;
    }

    /**
     * Exposed for diagnostics / tests: the configured retention window.
     */
    int getRetentionDays() {
        return retentionDays;
    }

    private void incrementPurged(int deleted) {
        if (meterRegistry == null) {
            return;
        }
        try {
            meterRegistry.counter(PURGED_COUNTER).increment(deleted);
        } catch (Exception e) {
            log.debug("Failed to increment {} metric: {}", PURGED_COUNTER, e.getMessage());
        }
    }
}
