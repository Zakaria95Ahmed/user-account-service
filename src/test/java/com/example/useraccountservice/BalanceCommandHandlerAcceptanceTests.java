package com.example.useraccountservice;

import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.LedgerEntry;
import com.example.useraccountservice.entity.OutboxEvent;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.exceptions.InvalidBalanceCommandException;
import com.example.useraccountservice.outbox.OutboxRetentionCleanup;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.LedgerEntryRepository;
import com.example.useraccountservice.repository.OutboxRepository;
import com.example.useraccountservice.repository.ProcessedEventRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.service.impl.BalanceCommandHandler;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.enums.BalanceCommandOutcome;
import com.novabank.contracts.enums.Currency;
import com.novabank.contracts.enums.RejectionReason;
import com.novabank.contracts.enums.TransactionDirection;
import com.novabank.contracts.enums.TransactionType;
import com.novabank.contracts.events.BalanceChangedEvent;
import com.novabank.contracts.events.BalanceCommand;
import com.novabank.contracts.events.BalanceCommandResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class BalanceCommandHandlerAcceptanceTests {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.liquibase.user", postgres::getUsername);
        registry.add("spring.liquibase.password", postgres::getPassword);
        registry.add("spring.liquibase.contexts", () -> "test");
        registry.add("app.bootstrap.admin.email", () -> "admin@novabank.local");
        registry.add("app.bootstrap.admin.password", () -> "StrongBootstrapPass!2026");
    }

    @Autowired private BalanceCommandHandler handler;
    @Autowired private AccountRepository accountRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private LedgerEntryRepository ledgerEntryRepository;
    @Autowired private OutboxRepository outboxRepository;
    @Autowired private ProcessedEventRepository processedEventRepository;
    @Autowired private OutboxRetentionCleanup retentionCleanup;
    @Autowired private JsonMapper jsonMapper;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void initJdbc() {
        jdbc = new JdbcTemplate(dataSource);
    }

    // ---------- helpers ----------

    private Account newAccount() {
        return newAccount(Currency.USD, AccountStatus.ACTIVE);
    }

    private Account newAccount(Currency currency, AccountStatus status) {
        return PhaseTwoTestSupport.createAccount(userRepository, accountRepository, currency, status);
    }

    private BigDecimal balanceOf(Account a) {
        return accountRepository.findByAccountNumber(a.getAccountNumber()).orElseThrow().getBalance();
    }

    private BalanceCommand deposit(Account to, String amount) {
        return PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, to.getAccountNumber(), amount, to.getCurrency());
    }

    private BalanceCommand withdrawal(Account from, String amount) {
        return PhaseTwoTestSupport.command(TransactionType.WITHDRAWAL, from.getAccountNumber(), null, amount, from.getCurrency());
    }

    private BalanceCommand transfer(Account from, Account to, String amount) {
        return PhaseTwoTestSupport.command(TransactionType.TRANSFER, from.getAccountNumber(), to.getAccountNumber(), amount, from.getCurrency());
    }

    private BalanceCommandResult result(String ref) {
        return PhaseTwoTestSupport.result(outboxRepository, jsonMapper, ref);
    }

    private List<BalanceChangedEvent> changed(String ref) {
        return PhaseTwoTestSupport.changed(outboxRepository, jsonMapper, ref);
    }

    private void fund(Account a, String amount) {
        BalanceCommand c = deposit(a, amount);
        handler.handle(c);
        assertThat(result(c.getTransactionReference()).getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);
    }

    private void assertRejected(BalanceCommand cmd, RejectionReason reason) {
        handler.handle(cmd);
        BalanceCommandResult r = result(cmd.getTransactionReference());
        assertThat(r.getOutcome()).isEqualTo(BalanceCommandOutcome.REJECTED);
        assertThat(r.getRejectionReason()).isEqualTo(reason);
        assertThat(r.getCommandId()).isEqualTo(cmd.getCommandId());
        assertThat(ledgerEntryRepository.countByCommandId(cmd.getCommandId())).isZero();
        assertThat(changed(cmd.getTransactionReference())).isEmpty();
        assertThat(processedEventRepository.existsByEventIdAndHandlerName(cmd.getCommandId(), BalanceCommandHandler.HANDLER_NAME)).isTrue();
    }

    private void assertReconciled(String number) {
        BigDecimal balance = accountRepository.findByAccountNumber(number).orElseThrow().getBalance();
        assertThat(ledgerEntryRepository.sumSignedBalanceByAccountNumber(number)).isEqualByComparingTo(balance);
        BigDecimal running = BigDecimal.ZERO;
        for (LedgerEntry e : ledgerEntryRepository.findByAccountNumberOrderByIdAsc(number)) {
            running = e.getDirection() == TransactionDirection.CREDIT ? running.add(e.getAmount()) : running.subtract(e.getAmount());
            assertThat(e.getBalanceAfter()).isEqualByComparingTo(running);
        }
        assertThat(running).isEqualByComparingTo(balance);
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------- money correctness ----------

    @Test
    void fiftyConcurrentWithdrawalsOf100From1000ApplyExactlyTenAndRejectForty() throws Exception {
        Account acc = newAccount();
        fund(acc, "1000");
        List<BalanceCommand> commands = IntStream.range(0, 50)
                .mapToObj(i -> withdrawal(acc, "100"))
                .toList();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (BalanceCommand c : commands) {
            tasks.add(() -> {
                handler.handle(c);
                return null;
            });
        }
        PhaseTwoTestSupport.runConcurrently(50, tasks);

        long applied = 0;
        long rejected = 0;
        long resultRows = 0;
        long changedRows = 0;
        for (BalanceCommand c : commands) {
            String ref = c.getTransactionReference();
            resultRows += PhaseTwoTestSupport.resultRows(outboxRepository, ref).size();
            changedRows += changed(ref).size();
            BalanceCommandResult r = result(ref);
            if (r.getOutcome() == BalanceCommandOutcome.APPLIED) {
                applied++;
            } else {
                rejected++;
                assertThat(r.getRejectionReason()).isEqualTo(RejectionReason.INSUFFICIENT_FUNDS);
            }
        }
        assertThat(applied).isEqualTo(10);
        assertThat(rejected).isEqualTo(40);
        assertThat(resultRows).isEqualTo(50);
        assertThat(changedRows).isEqualTo(10);
        assertThat(balanceOf(acc).toPlainString()).isEqualTo("0.0000");
        List<LedgerEntry> entries = ledgerEntryRepository.findByAccountNumberOrderByIdAsc(acc.getAccountNumber());
        assertThat(entries.stream().filter(e -> e.getDirection() == TransactionDirection.DEBIT).count()).isEqualTo(10);
        assertThat(entries.stream().filter(e -> e.getDirection() == TransactionDirection.CREDIT).count()).isEqualTo(1);
        assertReconciled(acc.getAccountNumber());
    }

    @Test
    void failureAfterDebitBeforeCreditRollsEverythingBackAndCommandCanBeReprocessed() {
        Account from = newAccount();
        Account to = newAccount();
        fund(from, "500");
        fund(to, "100");
        BalanceCommand cmd = transfer(from, to, "200");
        long ledgerBefore = ledgerEntryRepository.count();
        long outboxBefore = outboxRepository.count();

        jdbc.execute("CREATE OR REPLACE FUNCTION test_fail_on_credit() RETURNS trigger AS $$ BEGIN "
                + "IF NEW.account_number = '" + to.getAccountNumber() + "' AND NEW.balance > OLD.balance THEN "
                + "RAISE EXCEPTION 'injected failure after debit'; END IF; RETURN NEW; END; $$ LANGUAGE plpgsql");
        jdbc.execute("CREATE TRIGGER trg_test_fail_on_credit BEFORE UPDATE ON accounts "
                + "FOR EACH ROW EXECUTE FUNCTION test_fail_on_credit()");
        try {
            assertThatThrownBy(() -> handler.handle(cmd)).isInstanceOf(RuntimeException.class);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS trg_test_fail_on_credit ON accounts");
        }

        assertThat(balanceOf(from).toPlainString()).isEqualTo("500.0000");
        assertThat(balanceOf(to).toPlainString()).isEqualTo("100.0000");
        assertThat(ledgerEntryRepository.count()).isEqualTo(ledgerBefore);
        assertThat(ledgerEntryRepository.countByCommandId(cmd.getCommandId())).isZero();
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
        assertThat(processedEventRepository.existsByEventIdAndHandlerName(cmd.getCommandId(), BalanceCommandHandler.HANDLER_NAME)).isFalse();

        handler.handle(cmd);
        assertThat(result(cmd.getTransactionReference()).getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);
        assertThat(balanceOf(from).toPlainString()).isEqualTo("300.0000");
        assertThat(balanceOf(to).toPlainString()).isEqualTo("300.0000");
        assertThat(ledgerEntryRepository.countByCommandId(cmd.getCommandId())).isEqualTo(2);
    }

    @Test
    void duplicateCommandDeliveredSequentiallyIsAppliedOnce() {
        Account a = newAccount();
        Account b = newAccount();
        fund(a, "500");
        BalanceCommand cmd = transfer(a, b, "100");
        handler.handle(cmd);
        handler.handle(cmd);
        handler.handle(cmd);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("400.0000");
        assertThat(balanceOf(b).toPlainString()).isEqualTo("100.0000");
        assertThat(ledgerEntryRepository.countByCommandId(cmd.getCommandId())).isEqualTo(2);
        assertThat(PhaseTwoTestSupport.resultRows(outboxRepository, cmd.getTransactionReference())).hasSize(1);
        assertThat(changed(cmd.getTransactionReference())).hasSize(2);
    }

    @Test
    void duplicateCommandDeliveredConcurrentlyIsAppliedOnce() throws Exception {
        Account a = newAccount();
        Account b = newAccount();
        fund(a, "500");
        BalanceCommand cmd = transfer(a, b, "100");
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> {
                handler.handle(cmd);
                return null;
            });
        }
        PhaseTwoTestSupport.runConcurrently(10, tasks);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("400.0000");
        assertThat(balanceOf(b).toPlainString()).isEqualTo("100.0000");
        assertThat(ledgerEntryRepository.countByCommandId(cmd.getCommandId())).isEqualTo(2);
        assertThat(PhaseTwoTestSupport.resultRows(outboxRepository, cmd.getTransactionReference())).hasSize(1);
        assertThat(changed(cmd.getTransactionReference())).hasSize(2);
    }

    @Test
    void oppositeTransfersRunConcurrentlyWithoutDeadlockAndConserveMoney() throws Exception {
        Account a = newAccount();
        Account b = newAccount();
        fund(a, "1000");
        fund(b, "1000");
        List<BalanceCommand> commands = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            commands.add(transfer(a, b, "1"));
            commands.add(transfer(b, a, "1"));
        }
        List<Callable<Void>> tasks = new ArrayList<>();
        for (BalanceCommand c : commands) {
            tasks.add(() -> {
                handler.handle(c);
                return null;
            });
        }
        PhaseTwoTestSupport.runConcurrently(16, tasks);
        for (BalanceCommand c : commands) {
            assertThat(result(c.getTransactionReference()).getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);
        }
        assertThat(balanceOf(a).toPlainString()).isEqualTo("1000.0000");
        assertThat(balanceOf(b).toPlainString()).isEqualTo("1000.0000");
        assertReconciled(a.getAccountNumber());
        assertReconciled(b.getAccountNumber());
    }

    // ---------- rejection reasons ----------

    @Test
    void invalidAmountsAreRejectedWithInvalidAmount() {
        Account a = newAccount();
        fund(a, "10");
        for (String amount : new String[]{"0", "0.0000", "-5", "1.00001"}) {
            assertRejected(deposit(a, amount), RejectionReason.INVALID_AMOUNT);
        }
        assertRejected(PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, a.getAccountNumber(), null, Currency.USD), RejectionReason.INVALID_AMOUNT);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("10.0000");
    }

    @Test
    void amountsWithTrailingZerosBeyondFourDecimalsAreAccepted() {
        Account a = newAccount();
        BalanceCommand cmd = deposit(a, "1.50000");
        handler.handle(cmd);
        assertThat(result(cmd.getTransactionReference()).getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("1.5000");
    }

    @Test
    void transferToTheSameAccountIsRejectedWithSameAccount() {
        Account a = newAccount();
        fund(a, "100");
        assertRejected(transfer(a, a, "10"), RejectionReason.SAME_ACCOUNT);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("100.0000");
    }

    @Test
    void unknownOrMissingAccountsAreRejectedWithAccountNotFound() {
        Account real = newAccount();
        fund(real, "100");
        assertRejected(PhaseTwoTestSupport.command(TransactionType.WITHDRAWAL, "NOPE000001", null, "10", Currency.USD), RejectionReason.ACCOUNT_NOT_FOUND);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, "NOPE000002", "10", Currency.USD), RejectionReason.ACCOUNT_NOT_FOUND);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.TRANSFER, real.getAccountNumber(), "NOPE000003", "10", Currency.USD), RejectionReason.ACCOUNT_NOT_FOUND);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.TRANSFER, real.getAccountNumber(), null, "10", Currency.USD), RejectionReason.ACCOUNT_NOT_FOUND);
        assertThat(balanceOf(real).toPlainString()).isEqualTo("100.0000");
    }

    @Test
    void frozenOrClosedAccountsAreRejectedWithAccountNotActive() {
        Account active = newAccount();
        fund(active, "100");
        Account frozen = newAccount(Currency.USD, AccountStatus.FROZEN);
        Account closed = newAccount(Currency.USD, AccountStatus.CLOSED);
        assertRejected(deposit(frozen, "10"), RejectionReason.ACCOUNT_NOT_ACTIVE);
        assertRejected(withdrawal(closed, "10"), RejectionReason.ACCOUNT_NOT_ACTIVE);
        assertRejected(transfer(active, frozen, "10"), RejectionReason.ACCOUNT_NOT_ACTIVE);
        assertRejected(transfer(closed, active, "10"), RejectionReason.ACCOUNT_NOT_ACTIVE);
        assertThat(balanceOf(active).toPlainString()).isEqualTo("100.0000");
    }

    @Test
    void currencyMismatchIsRejectedWithCurrencyMismatch() {
        Account usd = newAccount();
        fund(usd, "100");
        Account eur = newAccount(Currency.EUR, AccountStatus.ACTIVE);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.WITHDRAWAL, usd.getAccountNumber(), null, "10", Currency.EUR), RejectionReason.CURRENCY_MISMATCH);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.TRANSFER, usd.getAccountNumber(), eur.getAccountNumber(), "10", Currency.USD), RejectionReason.CURRENCY_MISMATCH);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, usd.getAccountNumber(), "10", null), RejectionReason.CURRENCY_MISMATCH);
        assertThat(balanceOf(usd).toPlainString()).isEqualTo("100.0000");
    }

    @Test
    void withdrawalAboveBalanceIsRejectedWithInsufficientFunds() {
        Account a = newAccount();
        Account b = newAccount();
        fund(a, "50");
        assertRejected(withdrawal(a, "50.0001"), RejectionReason.INSUFFICIENT_FUNDS);
        assertRejected(transfer(a, b, "75"), RejectionReason.INSUFFICIENT_FUNDS);
        BalanceCommand exact = withdrawal(a, "50");
        handler.handle(exact);
        assertThat(result(exact.getTransactionReference()).getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("0.0000");
    }

    @Test
    void validationOrderIsAmountThenSameAccountThenNotFoundThenNotActiveThenCurrencyThenFunds() {
        Account active = newAccount();
        Account frozen = newAccount(Currency.USD, AccountStatus.FROZEN);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.TRANSFER, active.getAccountNumber(), active.getAccountNumber(), "0", Currency.USD), RejectionReason.INVALID_AMOUNT);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.TRANSFER, "NOPE000009", "NOPE000009", "5", Currency.USD), RejectionReason.SAME_ACCOUNT);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.TRANSFER, "NOPE000010", frozen.getAccountNumber(), "5", Currency.USD), RejectionReason.ACCOUNT_NOT_FOUND);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.TRANSFER, frozen.getAccountNumber(), active.getAccountNumber(), "5", Currency.EUR), RejectionReason.ACCOUNT_NOT_ACTIVE);
        assertRejected(PhaseTwoTestSupport.command(TransactionType.WITHDRAWAL, active.getAccountNumber(), null, "5", Currency.EUR), RejectionReason.CURRENCY_MISMATCH);
        assertRejected(withdrawal(active, "5"), RejectionReason.INSUFFICIENT_FUNDS);
    }

    @Test
    void invalidCommandsThrowNonRetryableExceptionAndWriteNothing() {
        long processedBefore = processedEventRepository.count();
        long outboxBefore = outboxRepository.count();
        Account a = newAccount();
        BalanceCommand blank = deposit(a, "1");
        blank.setCommandId("   ");
        BalanceCommand missing = deposit(a, "1");
        missing.setCommandId(null);
        BalanceCommand noType = deposit(a, "1");
        noType.setType(null);
        assertThatThrownBy(() -> handler.handle(blank)).isInstanceOf(InvalidBalanceCommandException.class);
        assertThatThrownBy(() -> handler.handle(missing)).isInstanceOf(InvalidBalanceCommandException.class);
        assertThatThrownBy(() -> handler.handle(noType)).isInstanceOf(InvalidBalanceCommandException.class);
        assertThatThrownBy(() -> handler.handle(null)).isInstanceOf(InvalidBalanceCommandException.class);
        assertThat(processedEventRepository.count()).isEqualTo(processedBefore);
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    }

    // ---------- events ----------

    @Test
    void appliedTransferWritesOneResultAndOneChangedEventPerAccountKeyedByAccountNumber() {
        Account a = newAccount();
        Account b = newAccount();
        fund(a, "300");
        BalanceCommand cmd = transfer(a, b, "120.5");
        handler.handle(cmd);
        String ref = cmd.getTransactionReference();
        BalanceCommandResult r = result(ref);
        assertThat(r.getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);
        assertThat(r.getRejectionReason()).isNull();
        assertThat(r.getFromBalanceAfter()).isEqualByComparingTo("179.5");
        assertThat(r.getToBalanceAfter()).isEqualByComparingTo("120.5");
        List<BalanceChangedEvent> events = changed(ref);
        assertThat(events).hasSize(2);
        BalanceChangedEvent debit = events.stream().filter(e -> e.getDirection() == TransactionDirection.DEBIT).findFirst().orElseThrow();
        BalanceChangedEvent credit = events.stream().filter(e -> e.getDirection() == TransactionDirection.CREDIT).findFirst().orElseThrow();
        assertThat(debit.getAccountNumber()).isEqualTo(a.getAccountNumber());
        assertThat(debit.getOwnerEmail()).isEqualTo(a.getUser().getEmail());
        assertThat(debit.getBalanceAfter()).isEqualByComparingTo("179.5");
        assertThat(credit.getAccountNumber()).isEqualTo(b.getAccountNumber());
        assertThat(credit.getBalanceAfter()).isEqualByComparingTo("120.5");
        List<OutboxEvent> keyedByAccount = outboxRepository.findByMessageKeyOrderByCreatedAtAsc(a.getAccountNumber()).stream()
                .filter(o -> KafkaTopics.ACCOUNT_BALANCE_CHANGED.equals(o.getTopic()))
                .filter(o -> o.getPayload().contains(ref))
                .toList();
        assertThat(keyedByAccount).hasSize(1);
        assertThat(keyedByAccount.get(0).getTypeId()).isEqualTo("balanceChanged");
        assertThat(PhaseTwoTestSupport.resultRows(outboxRepository, ref).get(0).getTypeId()).isEqualTo("balanceCommandResult");
        assertThat(PhaseTwoTestSupport.resultRows(outboxRepository, ref).get(0).getPublishedAt()).isNull();
    }

    // ---------- ledger ----------

    @Test
    void ledgerReconcilesWithBalancesAfterMixedOperationsAndSeedData() {
        Account a = newAccount();
        Account b = newAccount();
        Account c = newAccount();
        List<Account> accounts = List.of(a, b, c);
        for (Account acc : accounts) {
            fund(acc, "1000");
        }
        Random rnd = new Random(42);
        for (int i = 0; i < 90; i++) {
            Account x = accounts.get(rnd.nextInt(3));
            Account y = accounts.get(rnd.nextInt(3));
            String amount = String.valueOf(1 + rnd.nextInt(400));
            BalanceCommand cmd = switch (i % 3) {
                case 0 -> transfer(x, y, amount);
                case 1 -> withdrawal(x, amount);
                default -> deposit(y, amount);
            };
            handler.handle(cmd);
        }
        for (Account acc : accounts) {
            assertReconciled(acc.getAccountNumber());
        }
        assertReconciled("0010000001");
        assertReconciled("0010000002");
    }

    @Test
    void ledgerIsAppendOnlyAtDatabaseLevelAndUniquePerCommandAccountDirection() {
        Account a = newAccount();
        fund(a, "10");
        String number = a.getAccountNumber();
        LedgerEntry e = ledgerEntryRepository.findByAccountNumberOrderByIdAsc(number).get(0);
        assertThatThrownBy(() -> jdbc.update("UPDATE ledger_entries SET amount = amount WHERE account_number = ?", number))
                .isInstanceOf(DataAccessException.class)
                .isNotInstanceOf(BadSqlGrammarException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_entries WHERE account_number = ?", number))
                .isInstanceOf(DataAccessException.class)
                .isNotInstanceOf(BadSqlGrammarException.class);
        LedgerEntry copy = LedgerEntry.builder()
                .commandId(e.getCommandId())
                .transactionReference(e.getTransactionReference())
                .accountNumber(e.getAccountNumber())
                .direction(e.getDirection())
                .amount(e.getAmount())
                .balanceAfter(e.getBalanceAfter())
                .currency(e.getCurrency())
                .initiatedBy(e.getInitiatedBy())
                .createdAt(Instant.now())
                .build();
        assertThatThrownBy(() -> ledgerEntryRepository.save(copy)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(ledgerEntryRepository.findByAccountNumberOrderByIdAsc(number)).hasSize(1);
    }

    // ---------- locking / versioning ----------

    @Test
    void handlerWaitsForPessimisticLockHeldByStatusChangeAndThenSeesFrozenStatus() throws Exception {
        Account a = newAccount();
        fund(a, "100");
        BalanceCommand cmd = withdrawal(a, "10");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicReference<Future<?>> pending = new AtomicReference<>();
        try {
            new TransactionTemplate(txManager).executeWithoutResult(status -> {
                Account locked = accountRepository.findByAccountNumberForUpdate(a.getAccountNumber()).orElseThrow();
                locked.setAccountStatus(AccountStatus.FROZEN);
                accountRepository.saveAndFlush(locked);
                Future<?> f = pool.submit(() -> handler.handle(cmd));
                pending.set(f);
                pause(800);
                assertThat(f.isDone()).as("handler must wait for the row lock").isFalse();
            });
            pending.get().get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        BalanceCommandResult r = result(cmd.getTransactionReference());
        assertThat(r.getOutcome()).isEqualTo(BalanceCommandOutcome.REJECTED);
        assertThat(r.getRejectionReason()).isEqualTo(RejectionReason.ACCOUNT_NOT_ACTIVE);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("100.0000");
    }

    @Test
    void accountVersionIncrementsOnBalanceChangeAndStaleUpdateIsRejected() {
        Account a = newAccount();
        Long v0 = accountRepository.findByAccountNumber(a.getAccountNumber()).orElseThrow().getVersion();
        fund(a, "10");
        Long v1 = accountRepository.findByAccountNumber(a.getAccountNumber()).orElseThrow().getVersion();
        assertThat(v1).isGreaterThan(v0);
        Account s1 = accountRepository.findByAccountNumber(a.getAccountNumber()).orElseThrow();
        Account s2 = accountRepository.findByAccountNumber(a.getAccountNumber()).orElseThrow();
        s1.setBalance(new BigDecimal("11.0000"));
        accountRepository.saveAndFlush(s1);
        s2.setBalance(new BigDecimal("12.0000"));
        assertThatThrownBy(() -> accountRepository.saveAndFlush(s2)).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(balanceOf(a).toPlainString()).isEqualTo("11.0000");
    }

    // ---------- retention ----------

    @Test
    void retentionCleanupDeletesOnlyOldPublishedOutboxRowsAndOldProcessedEvents() {
        Instant now = Instant.now();
        UUID oldPublished = UUID.randomUUID();
        UUID recentPublished = UUID.randomUUID();
        UUID oldUnpublished = UUID.randomUUID();
        insertOutbox(oldPublished, now.minus(10, ChronoUnit.DAYS), now.minus(10, ChronoUnit.DAYS));
        insertOutbox(recentPublished, now.minus(1, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS));
        insertOutbox(oldUnpublished, now.minus(10, ChronoUnit.DAYS), null);
        String oldEvent = "old-" + UUID.randomUUID();
        String recentEvent = "recent-" + UUID.randomUUID();
        jdbc.update("INSERT INTO processed_events (event_id, handler_name, processed_at) VALUES (?, ?, ?)",
                oldEvent, "CleanupTestHandler", Timestamp.from(now.minus(40, ChronoUnit.DAYS)));
        jdbc.update("INSERT INTO processed_events (event_id, handler_name, processed_at) VALUES (?, ?, ?)",
                recentEvent, "CleanupTestHandler", Timestamp.from(now.minus(1, ChronoUnit.DAYS)));

        OutboxRetentionCleanup.CleanupSummary summary = retentionCleanup.cleanupNow(now);

        assertThat(summary.deletedOutboxRows()).isEqualTo(1);
        assertThat(summary.deletedProcessedEventRows()).isEqualTo(1);
        assertThat(outboxCount(oldPublished)).isZero();
        assertThat(outboxCount(recentPublished)).isEqualTo(1);
        assertThat(outboxCount(oldUnpublished)).isEqualTo(1);
        assertThat(processedCount(oldEvent)).isZero();
        assertThat(processedCount(recentEvent)).isEqualTo(1);
    }

    private void insertOutbox(UUID id, Instant createdAt, Instant publishedAt) {
        jdbc.update("INSERT INTO outbox (id, topic, message_key, type_id, payload, created_at, published_at, attempts) VALUES (?, ?, ?, ?, ?, ?, ?, 0)",
                id, "cleanup.test", "k-" + id, "cleanupTest", "{}",
                Timestamp.from(createdAt), publishedAt == null ? null : Timestamp.from(publishedAt));
    }

    private int outboxCount(UUID id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE id = ?", Integer.class, id);
    }

    private int processedCount(String eventId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM processed_events WHERE event_id = ?", Integer.class, eventId);
    }
}
