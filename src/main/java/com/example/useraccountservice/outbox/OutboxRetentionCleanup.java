package com.example.useraccountservice.outbox;

import com.example.useraccountservice.repository.OutboxRepository;
import com.example.useraccountservice.repository.ProcessedEventRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

/**
 * KI-129: Scheduled retention cleanup for published outbox rows and aged processed_events rows.
 */
@Service
@Slf4j
public class OutboxRetentionCleanup {

    private final OutboxRepository outboxRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final boolean cleanupEnabled;
    private final long outboxRetentionDays;
    private final long processedEventsRetentionDays;

    public OutboxRetentionCleanup(
            OutboxRepository outboxRepository,
            ProcessedEventRepository processedEventRepository,
            @Value("${app.outbox.cleanup-enabled:true}") boolean cleanupEnabled,
            @Value("${app.outbox.retention-days:7}") long outboxRetentionDays,
            @Value("${app.processed-events.retention-days:30}") long processedEventsRetentionDays
    ) {
        this.outboxRepository = outboxRepository;
        this.processedEventRepository = processedEventRepository;
        this.cleanupEnabled = cleanupEnabled;
        this.outboxRetentionDays = Math.max(1L, outboxRetentionDays);
        this.processedEventsRetentionDays = Math.max(1L, processedEventsRetentionDays);
    }

    @Scheduled(cron = "${app.outbox.cleanup-cron:0 0 3 * * *}", zone = "UTC")
    @Transactional
    public void scheduledCleanup() {
        if (!cleanupEnabled) {
            return;
        }
        cleanupNow(Instant.now());
    }

    @Transactional
    public CleanupSummary cleanupNow(Instant now) {
        Instant outboxCutoff = now.minus(Duration.ofDays(outboxRetentionDays));
        Instant processedCutoff = now.minus(Duration.ofDays(processedEventsRetentionDays));

        int deletedOutbox = outboxRepository.deletePublishedOlderThan(outboxCutoff);
        int deletedProcessed = processedEventRepository.deleteOlderThan(processedCutoff);

        if (deletedOutbox > 0 || deletedProcessed > 0) {
            log.info("Retention cleanup removed {} published outbox rows and {} processed_events rows",
                    deletedOutbox, deletedProcessed);
        }
        return new CleanupSummary(deletedOutbox, deletedProcessed);
    }

    public record CleanupSummary(int deletedOutboxRows, int deletedProcessedEventRows) {
    }
}
