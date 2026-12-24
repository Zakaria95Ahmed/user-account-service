package com.example.useraccountservice.repository;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Exposes the number of outbox rows that were not published yet as the gauge
 * nova.outbox.unpublished. The value is read from the database at scrape time.
 * NaN is reported when the database cannot be read, so a scrape never fails because of it.
 */
@Component
public class OutboxMetrics {

    public static final String UNPUBLISHED_GAUGE = "nova.outbox.unpublished";

    public OutboxMetrics(OutboxRepository outboxRepository, MeterRegistry registry) {
        Gauge.builder(UNPUBLISHED_GAUGE, outboxRepository, OutboxMetrics::unpublishedCount)
                .description("Outbox rows not yet published to Kafka")
                .register(registry);
    }

    private static double unpublishedCount(OutboxRepository repository) {
        try {
            return repository.countByPublishedAtIsNull();
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}