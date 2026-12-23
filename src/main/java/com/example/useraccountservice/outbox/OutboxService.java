package com.example.useraccountservice.outbox;

import com.example.useraccountservice.entity.OutboxEvent;
import com.example.useraccountservice.repository.OutboxRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class OutboxService {

    private final OutboxRepository outboxRepository;
    private final JsonMapper jsonMapper;

    @Transactional(propagation = Propagation.MANDATORY)
    public OutboxEvent enqueue(String topic, String messageKey, String typeId, Object payloadObject) {
        String payloadJson = jsonMapper.writeValueAsString(payloadObject);
        OutboxEvent event = OutboxEvent.builder()
                .id(UUID.randomUUID())
                .topic(topic)
                .messageKey(messageKey)
                .typeId(typeId)
                .payload(payloadJson)
                .createdAt(Instant.now().truncatedTo(ChronoUnit.MICROS))
                .attempts(0)
                .build();
        return outboxRepository.save(event);
    }

    /**
     * Re-queues a COPY of the stored result row (same payload, therefore the same eventId) when the original was already
     * published. The consumer dedupes by eventId, so a result that was lost downstream is applied exactly once.
     * An unpublished original is left alone: the relay will still send it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean republishPublished(String topic, String messageKey) {
        var first = outboxRepository.findByMessageKeyOrderByCreatedAtAsc(messageKey).stream()
                .filter(e -> topic.equals(e.getTopic()))
                .findFirst();
        if (first.isEmpty() || first.get().getPublishedAt() == null) {
            return false;
        }
        OutboxEvent original = first.get();
        outboxRepository.save(OutboxEvent.builder()
                .id(UUID.randomUUID())
                .topic(original.getTopic())
                .messageKey(original.getMessageKey())
                .typeId(original.getTypeId())
                .payload(original.getPayload())
                .createdAt(Instant.now().truncatedTo(ChronoUnit.MICROS))
                .attempts(0)
                .build());
        return true;
    }
}
