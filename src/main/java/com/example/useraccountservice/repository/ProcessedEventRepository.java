package com.example.useraccountservice.repository;

import com.example.useraccountservice.entity.ProcessedEvent;
import com.example.useraccountservice.entity.ProcessedEventId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

public interface ProcessedEventRepository extends JpaRepository<ProcessedEvent, ProcessedEventId> {

    @Modifying
    @Query(value = """
            INSERT INTO processed_events (event_id, handler_name, processed_at)
            VALUES (:eventId, :handlerName, :processedAt)
            ON CONFLICT (event_id, handler_name) DO NOTHING
            """, nativeQuery = true)
    int tryInsert(
            @Param("eventId") String eventId,
            @Param("handlerName") String handlerName,
            @Param("processedAt") Instant processedAt
    );

    boolean existsByEventIdAndHandlerName(String eventId, String handlerName);

    @Modifying
    @Query("DELETE FROM ProcessedEvent p WHERE p.processedAt < :cutoff")
    int deleteOlderThan(@Param("cutoff") Instant cutoff);
}
