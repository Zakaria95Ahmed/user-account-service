package com.example.useraccountservice;

import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.OutboxEvent;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.outbox.OutboxRelay;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.LedgerEntryRepository;
import com.example.useraccountservice.repository.OutboxRepository;
import com.example.useraccountservice.repository.ProcessedEventRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.service.impl.BalanceCommandHandler;
import com.novabank.contracts.constants.ContractTypeIds;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.enums.BalanceCommandOutcome;
import com.novabank.contracts.enums.Currency;
import com.novabank.contracts.enums.TransactionDirection;
import com.novabank.contracts.enums.TransactionType;
import com.novabank.contracts.events.BalanceChangedEvent;
import com.novabank.contracts.events.BalanceCommand;
import com.novabank.contracts.events.BalanceCommandResult;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@EmbeddedKafka(
        partitions = 1,
        topics = {
                KafkaTopics.ACCOUNT_BALANCE_COMMANDS,
                KafkaTopics.ACCOUNT_BALANCE_RESULTS,
                KafkaTopics.ACCOUNT_BALANCE_CHANGED,
                KafkaTopics.USER_REGISTERED,
                "account.balance.commands.DLT"
        },
        bootstrapServersProperty = "spring.kafka.bootstrap-servers")
class OutboxRelayAndListenerKafkaTests {

    private static final String TYPE_ID_HEADER = "__TypeId__";
    private static final String DLT_TOPIC = "account.balance.commands.DLT";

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
        registry.add("spring.kafka.listener.auto-startup", () -> "true");
        registry.add("spring.kafka.producer.properties.max.block.ms", () -> "5000");
        registry.add("spring.kafka.producer.properties.request.timeout.ms", () -> "5000");
        registry.add("spring.kafka.producer.properties.delivery.timeout.ms", () -> "10000");
    }

    @Autowired private BalanceCommandHandler handler;
    @Autowired private OutboxRelay outboxRelay;
    @Autowired private OutboxRepository outboxRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private LedgerEntryRepository ledgerEntryRepository;
    @Autowired private ProcessedEventRepository processedEventRepository;
    @Autowired private JsonMapper jsonMapper;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private EmbeddedKafkaBroker embeddedKafka;
    @Autowired
    @Qualifier("outboxKafkaTemplate")
    private KafkaTemplate<String, byte[]> commandTemplate;

    // ---------- helpers ----------

    private Account newAccount() {
        return PhaseTwoTestSupport.createAccount(userRepository, accountRepository, Currency.USD, AccountStatus.ACTIVE);
    }

    private BigDecimal balanceOf(Account a) {
        return accountRepository.findByAccountNumber(a.getAccountNumber()).orElseThrow().getBalance();
    }

    private void fund(Account a, String amount) {
        BalanceCommand c = PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, a.getAccountNumber(), amount, Currency.USD);
        handler.handle(c);
        assertThat(PhaseTwoTestSupport.result(outboxRepository, jsonMapper, c.getTransactionReference()).getOutcome())
                .isEqualTo(BalanceCommandOutcome.APPLIED);
    }

    private BalanceCommand withdrawal(Account a, String amount) {
        return PhaseTwoTestSupport.command(TransactionType.WITHDRAWAL, a.getAccountNumber(), null, amount, Currency.USD);
    }

    private void drain() {
        for (int i = 0; i < 20 && outboxRepository.countByPublishedAtIsNull() > 0; i++) {
            outboxRelay.publishBatch();
        }
        assertThat(outboxRepository.countByPublishedAtIsNull()).isZero();
    }

    private void sendCommand(BalanceCommand cmd) throws Exception {
        ProducerRecord<String, byte[]> rec = new ProducerRecord<>(
                KafkaTopics.ACCOUNT_BALANCE_COMMANDS, cmd.getTransactionReference(), jsonMapper.writeValueAsBytes(cmd));
        rec.headers().add(new RecordHeader(TYPE_ID_HEADER, ContractTypeIds.BALANCE_COMMAND.getBytes(StandardCharsets.UTF_8)));
        commandTemplate.send(rec).get(10, TimeUnit.SECONDS);
    }

    private void sendRaw(String key, byte[] value) throws Exception {
        ProducerRecord<String, byte[]> rec = new ProducerRecord<>(KafkaTopics.ACCOUNT_BALANCE_COMMANDS, key, value);
        rec.headers().add(new RecordHeader(TYPE_ID_HEADER, ContractTypeIds.BALANCE_COMMAND.getBytes(StandardCharsets.UTF_8)));
        commandTemplate.send(rec).get(10, TimeUnit.SECONDS);
    }

    private List<ConsumerRecord<String, byte[]>> readUntil(String topic, Predicate<ConsumerRecord<String, byte[]>> wanted, int expected) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, embeddedKafka.getBrokersAsString());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-reader-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        List<ConsumerRecord<String, byte[]>> found = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<String, byte[]>(props)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline && found.size() < expected) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(500))) {
                    if (wanted.test(r)) {
                        found.add(r);
                    }
                }
            }
        }
        return found;
    }

    private static String typeId(ConsumerRecord<String, byte[]> r) {
        Header h = r.headers().lastHeader(TYPE_ID_HEADER);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private void awaitResult(String ref) {
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> assertThat(PhaseTwoTestSupport.resultRows(outboxRepository, ref)).hasSize(1));
    }

    // ---------- tests ----------

    @Test
    void relayPublishesWithKeyAndTypeIdHeaderAndMarksRowsPublished() {
        drain();
        Account acc = newAccount();
        BalanceCommand cmd = PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, acc.getAccountNumber(), "250", Currency.USD);
        handler.handle(cmd);
        String ref = cmd.getTransactionReference();
        assertThat(outboxRepository.countByPublishedAtIsNull()).isGreaterThanOrEqualTo(2);

        drain();

        List<ConsumerRecord<String, byte[]>> results = readUntil(KafkaTopics.ACCOUNT_BALANCE_RESULTS, r -> ref.equals(r.key()), 1);
        assertThat(results).hasSize(1);
        assertThat(typeId(results.get(0))).isEqualTo("balanceCommandResult");
        BalanceCommandResult parsed = jsonMapper.readValue(new String(results.get(0).value(), StandardCharsets.UTF_8), BalanceCommandResult.class);
        assertThat(parsed.getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);

        List<ConsumerRecord<String, byte[]>> changed = readUntil(KafkaTopics.ACCOUNT_BALANCE_CHANGED, r -> acc.getAccountNumber().equals(r.key()), 1);
        assertThat(changed).hasSize(1);
        assertThat(typeId(changed.get(0))).isEqualTo("balanceChanged");
        BalanceChangedEvent ev = jsonMapper.readValue(new String(changed.get(0).value(), StandardCharsets.UTF_8), BalanceChangedEvent.class);
        assertThat(ev.getDirection()).isEqualTo(TransactionDirection.CREDIT);

        for (OutboxEvent row : outboxRepository.findByMessageKeyOrderByCreatedAtAsc(ref)) {
            assertThat(row.getPublishedAt()).isNotNull();
            assertThat(row.getAttempts()).isEqualTo(1);
        }
    }

    @Test
    void brokerOutageLosesNothingAndStopsBatchAtFirstFailureThenPublishesLater() {
        drain();
        Account acc = newAccount();
        BalanceCommand cmd = PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, acc.getAccountNumber(), "75", Currency.USD);
        handler.handle(cmd);
        String ref = cmd.getTransactionReference();

        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1");
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 500);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 1000);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1500);
        KafkaTemplate<String, byte[]> unreachable = new KafkaTemplate<String, byte[]>(new DefaultKafkaProducerFactory<String, byte[]>(props));
        try {
            OutboxRelay badRelay = new OutboxRelay(outboxRepository, unreachable, true, 50, 1000);
            Integer published = new TransactionTemplate(txManager).execute(s -> badRelay.publishBatch());
            assertThat(published).isZero();
        } finally {
            unreachable.destroy();
        }

        List<OutboxEvent> pending = outboxRepository.findAll().stream().filter(o -> o.getPublishedAt() == null).toList();
        assertThat(pending).hasSize(2);
        assertThat(pending.stream().mapToInt(OutboxEvent::getAttempts).sum()).as("batch stops at the first failed send").isEqualTo(1);
        assertThat(pending.stream().filter(o -> o.getLastError() != null).count()).isEqualTo(1);

        drain();

        List<ConsumerRecord<String, byte[]>> results = readUntil(KafkaTopics.ACCOUNT_BALANCE_RESULTS, r -> ref.equals(r.key()), 1);
        assertThat(results).hasSize(1);
        for (OutboxEvent row : outboxRepository.findByMessageKeyOrderByCreatedAtAsc(ref)) {
            assertThat(row.getPublishedAt()).isNotNull();
        }
    }

    @Test
    void listenerAppliesCommandFromKafkaEndToEndAndRelayPublishesTheResult() throws Exception {
        Account acc = newAccount();
        fund(acc, "300");
        BalanceCommand cmd = withdrawal(acc, "100");
        String ref = cmd.getTransactionReference();
        sendCommand(cmd);

        awaitResult(ref);

        BalanceCommandResult r = PhaseTwoTestSupport.result(outboxRepository, jsonMapper, ref);
        assertThat(r.getOutcome()).isEqualTo(BalanceCommandOutcome.APPLIED);
        assertThat(r.getFromBalanceAfter()).isEqualByComparingTo("200");
        assertThat(balanceOf(acc).toPlainString()).isEqualTo("200.0000");
        assertThat(ledgerEntryRepository.countByCommandId(cmd.getCommandId())).isEqualTo(1);

        drain();
        List<ConsumerRecord<String, byte[]>> results = readUntil(KafkaTopics.ACCOUNT_BALANCE_RESULTS, rec -> ref.equals(rec.key()), 1);
        assertThat(results).hasSize(1);
        assertThat(typeId(results.get(0))).isEqualTo("balanceCommandResult");
    }

    @Test
    void duplicateKafkaDeliveryOfTheSameCommandIsAppliedOnce() throws Exception {
        Account acc = newAccount();
        fund(acc, "300");
        BalanceCommand dup = withdrawal(acc, "100");
        BalanceCommand sentinel = withdrawal(acc, "1");
        sendCommand(dup);
        sendCommand(dup);
        sendCommand(sentinel);

        awaitResult(sentinel.getTransactionReference());

        assertThat(ledgerEntryRepository.countByCommandId(dup.getCommandId())).isEqualTo(1);
        assertThat(PhaseTwoTestSupport.resultRows(outboxRepository, dup.getTransactionReference())).hasSize(1);
        assertThat(balanceOf(acc).toPlainString()).isEqualTo("199.0000");
    }

    @Test
    void poisonAndInvalidCommandsGoToDltAndTheConsumerKeepsRunning() throws Exception {
        String poisonKey = "poison-" + UUID.randomUUID();
        sendRaw(poisonKey, "not-json".getBytes(StandardCharsets.UTF_8));

        BalanceCommand blank = PhaseTwoTestSupport.command(TransactionType.DEPOSIT, null, "NOPE000001", "5", Currency.USD);
        blank.setCommandId("");
        sendCommand(blank);

        List<ConsumerRecord<String, byte[]>> poison = readUntil(DLT_TOPIC, r -> poisonKey.equals(r.key()), 1);
        assertThat(poison).hasSize(1);
        assertThat(new String(poison.get(0).value(), StandardCharsets.UTF_8)).isEqualTo("not-json");

        String blankKey = blank.getTransactionReference();
        List<ConsumerRecord<String, byte[]>> invalid = readUntil(DLT_TOPIC, r -> blankKey.equals(r.key()), 1);
        assertThat(invalid).hasSize(1);
        assertThat(processedEventRepository.existsByEventIdAndHandlerName("", BalanceCommandHandler.HANDLER_NAME)).isFalse();
        assertThat(PhaseTwoTestSupport.resultRows(outboxRepository, blankKey)).isEmpty();

        Account acc = newAccount();
        fund(acc, "50");
        BalanceCommand after = withdrawal(acc, "20");
        sendCommand(after);
        awaitResult(after.getTransactionReference());
        assertThat(balanceOf(acc).toPlainString()).isEqualTo("30.0000");
    }
}
