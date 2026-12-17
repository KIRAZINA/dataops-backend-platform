package com.dataops.platform.streaming.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the Airlock outbox backlog gauge.
 *
 * <p>{@code dataops.outbox.pending} is backed by a live query against
 * {@code outbox_event} rather than by an in-memory counter, so it reflects rows
 * left behind by crashes, restarts, and other replicas. The supplier catches
 * every exception and reports {@code 0} on failure: a database hiccup must
 * never break {@code /actuator/prometheus} scraping.
 *
 * <p>Declared as a {@link MeterBinder} so it binds automatically to whichever
 * {@code MeterRegistry} the application configures, and is simply inert in
 * contexts without one.
 */
@Configuration
public class OutboxMetricsConfig {

    static final String OUTBOX_PENDING_GAUGE = "dataops.outbox.pending";

    @Bean
    public MeterBinder outboxPendingGauge(OutboxRepository outboxRepository) {
        return registry -> Gauge.builder(OUTBOX_PENDING_GAUGE, outboxRepository, repository -> {
                    try {
                        return repository.countByStatus(OutboxStatus.PENDING);
                    } catch (Exception e) {
                        // Never let a metrics scrape fail because the store is
                        // momentarily unavailable.
                        return 0;
                    }
                })
                .description("Outbox events currently waiting to be published (status=PENDING)")
                .register(registry);
    }
}
