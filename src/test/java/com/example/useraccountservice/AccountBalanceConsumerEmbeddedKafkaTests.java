package com.example.useraccountservice;

import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.repository.AccountRepository;
import com.jayway.jsonpath.JsonPath;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.producer.properties.max.block.ms=5000"
})
@ActiveProfiles("test")
@EmbeddedKafka(
        topics = {"balance-update-events", "balance-update-notification-events"},
        partitions = 1
)
@Testcontainers
@DirtiesContext
class AccountBalanceConsumerEmbeddedKafkaTests {

    private static final String INPUT_TOPIC = "balance-update-events";
    private static final String NOTIFICATION_TOPIC = "balance-update-notification-events";
    private static final String ALICE_ACCOUNT = "0010000001";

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
    }

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private EmbeddedKafkaBroker embeddedKafka;

    @BeforeEach
    void resetAliceBalance() {
        Account alice = accountRepository.findByAccountNumber(ALICE_ACCOUNT).orElseThrow();
        alice.setBalance(new BigDecimal("1000.0000"));
        accountRepository.saveAndFlush(alice);
    }

    @Test
    void creditBalanceUpdateEventIncrementsBalanceAndPublishesNotification() throws Exception {
        String reference = "DEP-KAFKA-" + UUID.randomUUID();
        String rawJson = """
                {
                  "accountNumber": "0010000001",
                  "amount": 250.25,
                  "transactionDirection": "CREDIT",
                  "transactionStatus": "SUCCESS",
                  "reference": "%s",
                  "currency": "USD",
                  "description": "Kafka credit test"
                }
                """.formatted(reference);

        try (Consumer<String, byte[]> notificationConsumer = createRawNotificationConsumer()) {
            sendRawBalanceUpdate(ALICE_ACCOUNT, rawJson, "balanceUpdate");

            ConsumerRecord<String, byte[]> notifRecord = awaitNotification(notificationConsumer, reference);
            awaitBalance(new BigDecimal("1250.2500"));

            assertThat(notifRecord.key()).isEqualTo("alice@novabank.local");
            Header typeHeader = notifRecord.headers().lastHeader("__TypeId__");
            assertThat(typeHeader).isNotNull();
            assertThat(new String(typeHeader.value(), StandardCharsets.UTF_8)).isEqualTo("balanceUpdate");

            String json = new String(notifRecord.value(), StandardCharsets.UTF_8);
            Map<String, Object> parsed = JsonPath.read(json, "$");
            assertThat(parsed.keySet()).containsExactlyInAnyOrder(
                    "email",
                    "firstName",
                    "accountNumber",
                    "amount",
                    "transactionDirection",
                    "reference",
                    "description",
                    "currentBalance"
            );
            assertThat(parsed.get("email")).isEqualTo("alice@novabank.local");
            assertThat(parsed.get("firstName")).isEqualTo("Alice");
            assertThat(parsed.get("accountNumber")).isEqualTo(ALICE_ACCOUNT);
            assertThat(parsed.get("transactionDirection")).isEqualTo("CREDIT");
            assertThat(parsed.get("reference")).isEqualTo(reference);
            assertThat(parsed.get("description")).isEqualTo("Kafka credit test");
            assertThat(new BigDecimal(parsed.get("amount").toString())).isEqualByComparingTo("250.25");
            assertThat(new BigDecimal(parsed.get("currentBalance").toString())).isEqualByComparingTo("1250.2500");
        }
    }

    @Test
    void debitBalanceUpdateEventDecrementsBalanceAndPublishesNotification() throws Exception {
        String reference = "WID-KAFKA-" + UUID.randomUUID();
        String rawJson = """
                {
                  "accountNumber": "0010000001",
                  "amount": 125.75,
                  "transactionDirection": "DEBIT",
                  "transactionStatus": "SUCCESS",
                  "reference": "%s",
                  "currency": "EUR",
                  "description": "Kafka debit test"
                }
                """.formatted(reference);

        try (Consumer<String, byte[]> notificationConsumer = createRawNotificationConsumer()) {
            sendRawBalanceUpdate(ALICE_ACCOUNT, rawJson, "balanceUpdate");

            ConsumerRecord<String, byte[]> notifRecord = awaitNotification(notificationConsumer, reference);
            awaitBalance(new BigDecimal("874.2500"));

            assertThat(notifRecord.key()).isEqualTo("alice@novabank.local");
            Header typeHeader = notifRecord.headers().lastHeader("__TypeId__");
            assertThat(typeHeader).isNotNull();
            assertThat(new String(typeHeader.value(), StandardCharsets.UTF_8)).isEqualTo("balanceUpdate");

            String json = new String(notifRecord.value(), StandardCharsets.UTF_8);
            Map<String, Object> parsed = JsonPath.read(json, "$");
            assertThat(parsed.keySet()).containsExactlyInAnyOrder(
                    "email",
                    "firstName",
                    "accountNumber",
                    "amount",
                    "transactionDirection",
                    "reference",
                    "description",
                    "currentBalance"
            );
            assertThat(parsed.get("email")).isEqualTo("alice@novabank.local");
            assertThat(parsed.get("firstName")).isEqualTo("Alice");
            assertThat(parsed.get("accountNumber")).isEqualTo(ALICE_ACCOUNT);
            assertThat(parsed.get("transactionDirection")).isEqualTo("DEBIT");
            assertThat(parsed.get("reference")).isEqualTo(reference);
            assertThat(parsed.get("description")).isEqualTo("Kafka debit test");
            assertThat(new BigDecimal(parsed.get("amount").toString())).isEqualByComparingTo("125.75");
            assertThat(new BigDecimal(parsed.get("currentBalance").toString())).isEqualByComparingTo("874.2500");
        }
    }

    private void sendRawBalanceUpdate(String key, String rawPayload, String typeIdHeader) throws Exception {
        Map<String, Object> props = KafkaTestUtils.producerProps(embeddedKafka);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);

        DefaultKafkaProducerFactory<String, byte[]> pf = new DefaultKafkaProducerFactory<>(props);
        try {
            KafkaTemplate<String, byte[]> template = new KafkaTemplate<>(pf);
            ProducerRecord<String, byte[]> record = new ProducerRecord<>(
                    INPUT_TOPIC,
                    key,
                    rawPayload.getBytes(StandardCharsets.UTF_8)
            );
            record.headers().add(new RecordHeader("__TypeId__", typeIdHeader.getBytes(StandardCharsets.UTF_8)));
            template.send(record).get(10, TimeUnit.SECONDS);
        } finally {
            pf.destroy();
        }
    }

    private Consumer<String, byte[]> createRawNotificationConsumer() {
        Map<String, Object> consumerProps = KafkaTestUtils.consumerProps(
                "user-account-notif-verify-" + UUID.randomUUID(),
                "false",
                embeddedKafka
        );
        consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");

        DefaultKafkaConsumerFactory<String, byte[]> cf = new DefaultKafkaConsumerFactory<>(consumerProps);
        Consumer<String, byte[]> consumer = cf.createConsumer();
        embeddedKafka.consumeFromAnEmbeddedTopic(consumer, NOTIFICATION_TOPIC);
        return consumer;
    }

    private ConsumerRecord<String, byte[]> awaitNotification(
            Consumer<String, byte[]> consumer,
            String expectedReference
    ) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadlineNanos) {
            ConsumerRecords<String, byte[]> records = KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(2));
            for (ConsumerRecord<String, byte[]> record : records.records(NOTIFICATION_TOPIC)) {
                String payload = new String(record.value(), StandardCharsets.UTF_8);
                if (payload.contains(expectedReference)) {
                    return record;
                }
            }
        }
        throw new AssertionError("Did not receive notification event for reference " + expectedReference);
    }

    private void awaitBalance(BigDecimal expectedBalance) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        BigDecimal latest = null;
        while (System.nanoTime() < deadlineNanos) {
            latest = accountRepository.findByAccountNumber(ALICE_ACCOUNT).orElseThrow().getBalance();
            if (latest.compareTo(expectedBalance) == 0) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(latest).isEqualByComparingTo(expectedBalance);
    }
}