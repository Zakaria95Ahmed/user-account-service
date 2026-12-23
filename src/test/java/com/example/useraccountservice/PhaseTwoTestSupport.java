package com.example.useraccountservice;

import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.OutboxEvent;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.enums.AccountType;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.OutboxRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.enums.Currency;
import com.novabank.contracts.enums.TransactionType;
import com.novabank.contracts.events.BalanceChangedEvent;
import com.novabank.contracts.events.BalanceCommand;
import com.novabank.contracts.events.BalanceCommandResult;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Shared helpers for the Phase 2a acceptance tests (not a Spring bean). */
final class PhaseTwoTestSupport {

    private static final AtomicLong SEQ = new AtomicLong(100_000_000L + Math.floorMod(System.nanoTime(), 800_000_000L));

    private PhaseTwoTestSupport() {
    }

    static Account createAccount(UserRepository users, AccountRepository accounts, Currency currency, AccountStatus status) {
        long n = SEQ.incrementAndGet();
        User user = users.saveAndFlush(User.builder()
                .email("t" + n + "@test.local")
                .password("not-a-real-hash")
                .firstName("Test")
                .lastName("User")
                .build());
        return accounts.saveAndFlush(Account.builder()
                .accountNumber("8" + n)
                .balance(new BigDecimal("0.0000"))
                .currency(currency)
                .accountType(AccountType.SAVINGS)
                .accountStatus(status)
                .user(user)
                .build());
    }

    static BalanceCommand command(TransactionType type, String from, String to, String amount, Currency currency) {
        return BalanceCommand.builder()
                .commandId(UUID.randomUUID().toString())
                .transactionReference(UUID.randomUUID().toString())
                .type(type)
                .fromAccountNumber(from)
                .toAccountNumber(to)
                .amount(amount == null ? null : new BigDecimal(amount))
                .currency(currency)
                .description("acceptance test")
                .initiatedBy("tester@novabank.local")
                .occurredAt(Instant.now())
                .build();
    }

    static List<OutboxEvent> resultRows(OutboxRepository repo, String ref) {
        return repo.findByMessageKeyOrderByCreatedAtAsc(ref).stream()
                .filter(o -> KafkaTopics.ACCOUNT_BALANCE_RESULTS.equals(o.getTopic()))
                .toList();
    }

    static BalanceCommandResult result(OutboxRepository repo, JsonMapper mapper, String ref) {
        List<OutboxEvent> rows = resultRows(repo, ref);
        if (rows.size() != 1) {
            throw new AssertionError("expected exactly one result row for " + ref + " but found " + rows.size());
        }
        return mapper.readValue(rows.get(0).getPayload(), BalanceCommandResult.class);
    }

    static List<BalanceChangedEvent> changed(OutboxRepository repo, JsonMapper mapper, String ref) {
        return repo.findByTopicOrderByCreatedAtAsc(KafkaTopics.ACCOUNT_BALANCE_CHANGED).stream()
                .map(o -> mapper.readValue(o.getPayload(), BalanceChangedEvent.class))
                .filter(e -> ref.equals(e.getTransactionReference()))
                .toList();
    }

    static <T> List<T> runConcurrently(int threads, List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) {
                out.add(f.get(120, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
