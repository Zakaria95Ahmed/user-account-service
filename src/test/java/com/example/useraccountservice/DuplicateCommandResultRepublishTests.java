package com.example.useraccountservice;

import com.example.useraccountservice.entity.OutboxEvent;
import com.example.useraccountservice.outbox.OutboxService;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.LedgerEntryRepository;
import com.example.useraccountservice.repository.OutboxRepository;
import com.example.useraccountservice.repository.ProcessedEventRepository;
import com.example.useraccountservice.service.impl.BalanceCommandHandler;
import com.novabank.contracts.constants.ContractTypeIds;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.enums.TransactionType;
import com.novabank.contracts.events.BalanceCommand;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DuplicateCommandResultRepublishTests {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-01-01T10:00:01Z");

    private final ProcessedEventRepository processed = mock(ProcessedEventRepository.class);
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final LedgerEntryRepository ledger = mock(LedgerEntryRepository.class);
    private final OutboxService outboxService = mock(OutboxService.class);
    private final BalanceCommandHandler handler = new BalanceCommandHandler(processed, accounts, ledger, outboxService);

    private final OutboxRepository outboxRepository = mock(OutboxRepository.class);
    private final OutboxService realOutbox = new OutboxService(outboxRepository, null);

    private static BalanceCommand command() {
        return BalanceCommand.builder()
                .commandId("cmd-1")
                .transactionReference("TRF-1")
                .type(TransactionType.TRANSFER)
                .build();
    }

    private static OutboxEvent resultRow(String topic, Instant publishedAt) {
        return OutboxEvent.builder()
                .id(UUID.randomUUID())
                .topic(topic)
                .messageKey("TRF-1")
                .typeId(ContractTypeIds.BALANCE_COMMAND_RESULT)
                .payload("{\"eventId\":\"evt-1\",\"commandId\":\"cmd-1\"}")
                .createdAt(T0)
                .publishedAt(publishedAt)
                .attempts(0)
                .build();
    }

    @Test
    void duplicateCommandRepublishesTheStoredResultWithoutTouchingBalances() {
        when(processed.tryInsert(eq("cmd-1"), eq(BalanceCommandHandler.HANDLER_NAME), any(Instant.class))).thenReturn(0);
        when(outboxService.republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, "TRF-1")).thenReturn(true);

        handler.handle(command());

        verify(outboxService).republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, "TRF-1");
        verifyNoInteractions(accounts, ledger);
        verify(outboxService, never()).enqueue(any(), any(), any(), any());
    }

    @Test
    void duplicateCommandWithoutAStoredResultIsIgnoredQuietly() {
        when(processed.tryInsert(eq("cmd-1"), eq(BalanceCommandHandler.HANDLER_NAME), any(Instant.class))).thenReturn(0);
        when(outboxService.republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, "TRF-1")).thenReturn(false);

        handler.handle(command());

        verifyNoInteractions(accounts, ledger);
        verify(outboxService, never()).enqueue(any(), any(), any(), any());
    }

    @Test
    void republishCopiesAPublishedResultRowWithANewRowIdAndTheSamePayload() {
        OutboxEvent original = resultRow(KafkaTopics.ACCOUNT_BALANCE_RESULTS, T1);
        when(outboxRepository.findByMessageKeyOrderByCreatedAtAsc("TRF-1")).thenReturn(List.of(original));

        boolean republished = realOutbox.republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, "TRF-1");

        assertThat(republished).isTrue();
        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxRepository).save(captor.capture());
        OutboxEvent copy = captor.getValue();
        assertThat(copy.getId()).isNotNull().isNotEqualTo(original.getId());
        assertThat(copy.getTopic()).isEqualTo(original.getTopic());
        assertThat(copy.getMessageKey()).isEqualTo("TRF-1");
        assertThat(copy.getTypeId()).isEqualTo(original.getTypeId());
        assertThat(copy.getPayload()).isEqualTo(original.getPayload());
        assertThat(copy.getPublishedAt()).isNull();
        assertThat(copy.getAttempts()).isZero();
    }

    @Test
    void republishDoesNothingWhileTheOriginalResultIsStillUnpublished() {
        when(outboxRepository.findByMessageKeyOrderByCreatedAtAsc("TRF-1"))
                .thenReturn(List.of(resultRow(KafkaTopics.ACCOUNT_BALANCE_RESULTS, null)));

        boolean republished = realOutbox.republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, "TRF-1");

        assertThat(republished).isFalse();
        verify(outboxRepository, never()).save(any());
    }

    @Test
    void republishIgnoresRowsOfOtherTopicsAndMissingRows() {
        when(outboxRepository.findByMessageKeyOrderByCreatedAtAsc("TRF-1"))
                .thenReturn(List.of(resultRow(KafkaTopics.ACCOUNT_BALANCE_CHANGED, T1)));
        when(outboxRepository.findByMessageKeyOrderByCreatedAtAsc("TRF-2")).thenReturn(List.of());

        assertThat(realOutbox.republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, "TRF-1")).isFalse();
        assertThat(realOutbox.republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, "TRF-2")).isFalse();
        verify(outboxRepository, never()).save(any());
    }
}