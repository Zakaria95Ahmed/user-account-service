package com.example.useraccountservice.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class OutboxMetricsTests {

    @Test
    void unpublishedGaugeReportsTheRepositoryCount() {
        OutboxRepository repository = mock(OutboxRepository.class);
        when(repository.countByPublishedAtIsNull()).thenReturn(7L);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new OutboxMetrics(repository, registry);
        assertEquals(7.0, registry.get(OutboxMetrics.UNPUBLISHED_GAUGE).gauge().value(), 0.0001);
    }

    @Test
    void unpublishedGaugeIsNaNWhenTheRepositoryThrows() {
        OutboxRepository repository = mock(OutboxRepository.class);
        when(repository.countByPublishedAtIsNull()).thenThrow(new IllegalStateException("db down"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new OutboxMetrics(repository, registry);
        assertTrue(Double.isNaN(registry.get(OutboxMetrics.UNPUBLISHED_GAUGE).gauge().value()));
    }
}