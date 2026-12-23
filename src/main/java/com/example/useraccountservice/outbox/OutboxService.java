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
}
