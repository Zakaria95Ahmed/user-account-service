package com.example.useraccountservice.outbox;

import com.example.useraccountservice.entity.OutboxEvent;
import com.example.useraccountservice.repository.OutboxRepository;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Transactional-outbox relay.
 * The claim query (FOR UPDATE SKIP LOCKED), every send (waiting for the broker ack) and the
 * published_at update all happen inside ONE transaction, so the row locks are held until the batch
 * is finished and several instances never publish the same row. The batch stops at the first failed
 * send so messages of the same key are never published out of order.
 * The scheduler invokes {@link #scheduledPoll()} through the Spring proxy, so @Transactional applies.
 */
@Service
@Slf4j
public class OutboxRelay {

    private static final String TYPE_ID_HEADER = "__TypeId__";
    private static final int MAX_ERROR_LENGTH = 500;

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, byte[]> outboxKafkaTemplate;
    private final boolean relayEnabled;
    private final int batchSize;
    private final long sendTimeoutMs;

    public OutboxRelay(
            OutboxRepository outboxRepository,
            @Qualifier("outboxKafkaTemplate") KafkaTemplate<String, byte[]> outboxKafkaTemplate,
            @Value("${app.outbox.relay-enabled:true}") boolean relayEnabled,
            @Value("${app.outbox.batch-size:50}") int batchSize,
            @Value("${app.outbox.send-timeout-ms:5000}") long sendTimeoutMs
    ) {
        this.outboxRepository = outboxRepository;
        this.outboxKafkaTemplate = outboxKafkaTemplate;
        this.relayEnabled = relayEnabled;
        this.batchSize = Math.max(1, batchSize);
        this.sendTimeoutMs = Math.max(200L, sendTimeoutMs);
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:500}")
    @Transactional
    public void scheduledPoll() {
        if (!relayEnabled) {
            return;
        }
        publishBatch();
    }

    @Transactional
    public int publishBatch() {
        List<OutboxEvent> batch = outboxRepository.claimNextUnpublishedBatch(batchSize);
        if (batch.isEmpty()) {
            return 0;
        }
        int publishedCount = 0;
        for (OutboxEvent event : batch) {
            event.setAttempts(event.getAttempts() + 1);
            try {
                ProducerRecord<String, byte[]> record = new ProducerRecord<>(
                        event.getTopic(),
                        event.getMessageKey(),
                        event.getPayload().getBytes(StandardCharsets.UTF_8)
                );
                record.headers().add(new RecordHeader(
                        TYPE_ID_HEADER,
                        event.getTypeId().getBytes(StandardCharsets.UTF_8)
                ));
                outboxKafkaTemplate.send(record).get(sendTimeoutMs, TimeUnit.MILLISECONDS);
                event.setPublishedAt(Instant.now().truncatedTo(ChronoUnit.MICROS));
                event.setLastError(null);
                outboxRepository.save(event);
                publishedCount++;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                event.setLastError(truncateError(ie));
                outboxRepository.save(event);
                log.warn("Outbox relay interrupted while publishing id={} topic={}", event.getId(), event.getTopic());
                break;
            } catch (Exception ex) {
                event.setLastError(truncateError(ex));
                outboxRepository.save(event);
                log.warn("Outbox publish failed id={} topic={} attempts={} errorType={} - batch stopped to preserve ordering",
                        event.getId(), event.getTopic(), event.getAttempts(), ex.getClass().getSimpleName());
                break;
            }
        }
        return publishedCount;
    }

    private String truncateError(Throwable ex) {
        Throwable root = ex.getCause() != null ? ex.getCause() : ex;
        String summary = root.getClass().getSimpleName()
                + (root.getMessage() != null ? ": " + root.getMessage() : "");
        return summary.length() <= MAX_ERROR_LENGTH
                ? summary
                : summary.substring(0, MAX_ERROR_LENGTH);
    }
}