package com.example.useraccountservice.service.impl;

import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.LedgerEntry;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.exceptions.InvalidBalanceCommandException;
import com.example.useraccountservice.outbox.OutboxService;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.LedgerEntryRepository;
import com.example.useraccountservice.repository.ProcessedEventRepository;
import com.novabank.contracts.constants.ContractTypeIds;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.enums.BalanceCommandOutcome;
import com.novabank.contracts.enums.Currency;
import com.novabank.contracts.enums.RejectionReason;
import com.novabank.contracts.enums.TransactionDirection;
import com.novabank.contracts.enums.TransactionType;
import com.novabank.contracts.events.BalanceChangedEvent;
import com.novabank.contracts.events.BalanceCommand;
import com.novabank.contracts.events.BalanceCommandResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class BalanceCommandHandler {

    public static final String HANDLER_NAME = "BalanceCommandHandler";

    private final ProcessedEventRepository processedEventRepository;
    private final AccountRepository accountRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final OutboxService outboxService;

    @Transactional
    public void handle(BalanceCommand command) {
        if (command == null || command.getCommandId() == null || command.getCommandId().isBlank()) {
            throw new InvalidBalanceCommandException("BalanceCommand commandId must not be null or blank");
        }
        if (command.getType() == null) {
            throw new InvalidBalanceCommandException("BalanceCommand type must not be null");
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String commandId = command.getCommandId().trim();

        // 1a) Dedupe atomically via PostgreSQL ON CONFLICT DO NOTHING (safe under concurrent duplicate delivery)
        int inserted = processedEventRepository.tryInsert(commandId, HANDLER_NAME, now);
        if (inserted == 0) {
            log.info("Duplicate BalanceCommand ignored (commandId={}, reference={})",
                    commandId, command.getTransactionReference());
            if (command.getTransactionReference() != null
                    && outboxService.republishPublished(KafkaTopics.ACCOUNT_BALANCE_RESULTS, command.getTransactionReference())) {
                log.warn("Re-published the stored result for a duplicate BalanceCommand (commandId={}, reference={})",
                        commandId, command.getTransactionReference());
            }
            return;
        }

        // 1c.1) Validate amount: null / <= 0 / scale > 4 => INVALID_AMOUNT
        BigDecimal rawAmount = command.getAmount();
        if (rawAmount == null || rawAmount.compareTo(BigDecimal.ZERO) <= 0 || rawAmount.stripTrailingZeros().scale() > 4) {
            enqueueRejectedResult(command, commandId, RejectionReason.INVALID_AMOUNT, now);
            return;
        }
        BigDecimal normalizedAmount = rawAmount.setScale(4, RoundingMode.UNNECESSARY);

        TransactionType type = command.getType();
        String fromAccNum = trimToNull(command.getFromAccountNumber());
        String toAccNum = trimToNull(command.getToAccountNumber());

        // 1c.2) Validate same account for TRANSFER => SAME_ACCOUNT
        if (type == TransactionType.TRANSFER && fromAccNum != null && fromAccNum.equals(toAccNum)) {
            enqueueRejectedResult(command, commandId, RejectionReason.SAME_ACCOUNT, now);
            return;
        }

        // 1c.3) Validate required account numbers for the command type
        List<String> requiredNumbers = requiredAccountNumbers(type, fromAccNum, toAccNum);
        if (requiredNumbers == null) {
            enqueueRejectedResult(command, commandId, RejectionReason.ACCOUNT_NOT_FOUND, now);
            return;
        }

        // 1b) Acquire pessimistic write locks in fixed ascending accountNumber order (prevents A->B vs B->A deadlocks)
        List<String> sortedNumbers = new ArrayList<>(requiredNumbers);
        sortedNumbers.sort(Comparator.naturalOrder());

        Map<String, Account> acquiredAccounts = new HashMap<>();
        for (String accNum : sortedNumbers) {
            Account account = accountRepository.findByAccountNumberForUpdate(accNum).orElse(null);
            if (account == null) {
                enqueueRejectedResult(command, commandId, RejectionReason.ACCOUNT_NOT_FOUND, now);
                return;
            }
            acquiredAccounts.put(accNum, account);
        }

        Account fromAccount = fromAccNum != null ? acquiredAccounts.get(fromAccNum) : null;
        Account toAccount = toAccNum != null ? acquiredAccounts.get(toAccNum) : null;

        // 1c.4) Validate account status == ACTIVE for every affected account
        if ((fromAccount != null && fromAccount.getAccountStatus() != AccountStatus.ACTIVE)
                || (toAccount != null && toAccount.getAccountStatus() != AccountStatus.ACTIVE)) {
            enqueueRejectedResult(command, commandId, RejectionReason.ACCOUNT_NOT_ACTIVE, now);
            return;
        }

        // 1c.5) Validate currency matches command currency and across from/to accounts
        Currency commandCurrency = command.getCurrency();
        if (commandCurrency == null
                || (fromAccount != null && fromAccount.getCurrency() != commandCurrency)
                || (toAccount != null && toAccount.getCurrency() != commandCurrency)) {
            enqueueRejectedResult(command, commandId, RejectionReason.CURRENCY_MISMATCH, now);
            return;
        }

        // 1c.6) Validate sufficient balance for debit operations
        if (fromAccount != null && fromAccount.getBalance().compareTo(normalizedAmount) < 0) {
            enqueueRejectedResult(command, commandId, RejectionReason.INSUFFICIENT_FUNDS, now);
            return;
        }

        // 1d) Apply balance updates + append-only ledger entries in the same DB transaction
        // KI-123: Command data is trusted internal Kafka input (no owner-vs-initiatedBy check here; ACLs belong to nova-infra).
        BigDecimal fromBalanceAfter = null;
        BigDecimal toBalanceAfter = null;

        if (fromAccount != null) {
            BigDecimal updatedFromBalance = fromAccount.getBalance()
                    .subtract(normalizedAmount)
                    .setScale(4, RoundingMode.UNNECESSARY);
            fromAccount.setBalance(updatedFromBalance);
            accountRepository.saveAndFlush(fromAccount);
            fromBalanceAfter = updatedFromBalance;

            ledgerEntryRepository.save(LedgerEntry.builder()
                    .commandId(commandId)
                    .transactionReference(command.getTransactionReference())
                    .accountNumber(fromAccount.getAccountNumber())
                    .direction(TransactionDirection.DEBIT)
                    .amount(normalizedAmount)
                    .balanceAfter(updatedFromBalance)
                    .currency(commandCurrency)
                    .initiatedBy(command.getInitiatedBy())
                    .createdAt(now)
                    .build());
        }

        if (toAccount != null) {
            BigDecimal updatedToBalance = toAccount.getBalance()
                    .add(normalizedAmount)
                    .setScale(4, RoundingMode.UNNECESSARY);
            toAccount.setBalance(updatedToBalance);
            accountRepository.saveAndFlush(toAccount);
            toBalanceAfter = updatedToBalance;

            ledgerEntryRepository.save(LedgerEntry.builder()
                    .commandId(commandId)
                    .transactionReference(command.getTransactionReference())
                    .accountNumber(toAccount.getAccountNumber())
                    .direction(TransactionDirection.CREDIT)
                    .amount(normalizedAmount)
                    .balanceAfter(updatedToBalance)
                    .currency(commandCurrency)
                    .initiatedBy(command.getInitiatedBy())
                    .createdAt(now)
                    .build());
        }

        // 1f) Write BalanceCommandResult + per-account BalanceChangedEvent rows to outbox in the same DB tx
        BalanceCommandResult resultEvent = BalanceCommandResult.builder()
                .eventId(UUID.randomUUID().toString())
                .commandId(commandId)
                .transactionReference(command.getTransactionReference())
                .outcome(BalanceCommandOutcome.APPLIED)
                .rejectionReason(null)
                .fromBalanceAfter(fromBalanceAfter)
                .toBalanceAfter(toBalanceAfter)
                .occurredAt(now)
                .build();

        outboxService.enqueue(
                KafkaTopics.ACCOUNT_BALANCE_RESULTS,
                command.getTransactionReference(),
                ContractTypeIds.BALANCE_COMMAND_RESULT,
                resultEvent
        );

        if (fromAccount != null) {
            enqueueBalanceChanged(fromAccount, TransactionDirection.DEBIT, type, normalizedAmount,
                    fromBalanceAfter, commandCurrency, command.getTransactionReference(), now);
        }
        if (toAccount != null) {
            enqueueBalanceChanged(toAccount, TransactionDirection.CREDIT, type, normalizedAmount,
                    toBalanceAfter, commandCurrency, command.getTransactionReference(), now);
        }
    }

    private void enqueueBalanceChanged(
            Account account,
            TransactionDirection direction,
            TransactionType type,
            BigDecimal amount,
            BigDecimal balanceAfter,
            Currency currency,
            String transactionReference,
            Instant occurredAt
    ) {
        String ownerEmail = account.getUser() != null ? account.getUser().getEmail() : null;
        BalanceChangedEvent changedEvent = BalanceChangedEvent.builder()
                .eventId(UUID.randomUUID().toString())
                .accountNumber(account.getAccountNumber())
                .ownerEmail(ownerEmail)
                .direction(direction)
                .type(type)
                .amount(amount)
                .balanceAfter(balanceAfter)
                .currency(currency)
                .transactionReference(transactionReference)
                .occurredAt(occurredAt)
                .build();

        // KI-121: BalanceChangedEvent Kafka key = accountNumber
        outboxService.enqueue(
                KafkaTopics.ACCOUNT_BALANCE_CHANGED,
                account.getAccountNumber(),
                ContractTypeIds.BALANCE_CHANGED,
                changedEvent
        );
    }

    private void enqueueRejectedResult(
            BalanceCommand command,
            String commandId,
            RejectionReason reason,
            Instant occurredAt
    ) {
        BalanceCommandResult rejected = BalanceCommandResult.builder()
                .eventId(UUID.randomUUID().toString())
                .commandId(commandId)
                .transactionReference(command.getTransactionReference())
                .outcome(BalanceCommandOutcome.REJECTED)
                .rejectionReason(reason)
                .fromBalanceAfter(null)
                .toBalanceAfter(null)
                .occurredAt(occurredAt)
                .build();

        outboxService.enqueue(
                KafkaTopics.ACCOUNT_BALANCE_RESULTS,
                command.getTransactionReference(),
                ContractTypeIds.BALANCE_COMMAND_RESULT,
                rejected
        );
    }

    private List<String> requiredAccountNumbers(TransactionType type, String fromAccNum, String toAccNum) {
        return switch (type) {
            case DEPOSIT -> toAccNum == null ? null : List.of(toAccNum);
            case WITHDRAWAL -> fromAccNum == null ? null : List.of(fromAccNum);
            case TRANSFER -> (fromAccNum == null || toAccNum == null) ? null : List.of(fromAccNum, toAccNum);
        };
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
