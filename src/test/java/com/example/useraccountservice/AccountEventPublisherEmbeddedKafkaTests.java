package com.example.useraccountservice;

import com.example.useraccountservice.kafka.service.AccountEventPublisher;
import com.jayway.jsonpath.JsonPath;
import com.novabank.contracts.enums.TransactionDirection;
import com.novabank.contracts.events.BalanceUpdateEvent;
import com.novabank.contracts.events.UserRegistrationEvent;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringJUnitConfig(classes = AccountEventPublisherEmbeddedKafkaTests.KafkaTestConfig.class)
@EmbeddedKafka(
        topics = {"user-registered-events", "balance-update-notification-events"},
        partitions = 1
)
@TestPropertySource(
        locations = "classpath:application.properties",
        properties = "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}"
)
@DirtiesContext
class AccountEventPublisherEmbeddedKafkaTests {

    private static final String USER_TOPIC = "user-registered-events";
    private static final String BALANCE_UPDATE_TOPIC = "balance-update-notification-events";

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(KafkaAutoConfiguration.class)
    static class KafkaTestConfig {

        @Bean
        AccountEventPublisher accountEventPublisher(KafkaTemplate<String, Object> kafkaTemplate) {
            return new AccountEventPublisher(kafkaTemplate);
        }
    }

    @Autowired
    private AccountEventPublisher accountEventPublisher;

    @Autowired
    private EmbeddedKafkaBroker embeddedKafka;

    @Test
    void publishedUserRegistrationEventSendsExpectedJsonAndLogicalTypeIdHeader() {
        String accountNumber = "00" + UUID.randomUUID().toString().substring(0, 8);
        UserRegistrationEvent event = UserRegistrationEvent.builder()
                .email("alice@novabank.local")
                .firstName("Alice")
                .lastName("Smith")
                .accountNumber(accountNumber)
                .bankName("NOVA BANK")
                .build();

        try (Consumer<String, byte[]> consumer = createRawConsumer(USER_TOPIC)) {
            accountEventPublisher.publishedUserRegistrationEvent(event);

            ConsumerRecord<String, byte[]> record = awaitRecordContaining(consumer, USER_TOPIC, accountNumber);

            assertThat(record.key()).isEqualTo("alice@novabank.local");

            Header typeHeader = record.headers().lastHeader("__TypeId__");
            assertThat(typeHeader).isNotNull();
            assertThat(new String(typeHeader.value(), StandardCharsets.UTF_8))
                    .isEqualTo("userRegistered");

            String json = new String(record.value(), StandardCharsets.UTF_8);
            Map<String, Object> parsed = JsonPath.read(json, "$");
            assertThat(parsed.keySet()).containsExactlyInAnyOrder(
                    "email",
                    "firstName",
                    "lastName",
                    "accountNumber",
                    "bankName"
            );
            assertThat(parsed.get("email")).isEqualTo("alice@novabank.local");
            assertThat(parsed.get("firstName")).isEqualTo("Alice");
            assertThat(parsed.get("lastName")).isEqualTo("Smith");
            assertThat(parsed.get("accountNumber")).isEqualTo(accountNumber);
            assertThat(parsed.get("bankName")).isEqualTo("NOVA BANK");
        }
    }

    @Test
    void publishTransactionNotificationEventSendsExpectedJsonAndLogicalTypeIdHeader() {
        String reference = "DEP-" + UUID.randomUUID();
        BalanceUpdateEvent event = BalanceUpdateEvent.builder()
                .email("alice@novabank.local")
                .firstName("Alice")
                .accountNumber("0010000001")
                .amount(new BigDecimal("125.50"))
                .transactionDirection(TransactionDirection.CREDIT)
                .reference(reference)
                .description("Salary")
                .currentBalance(new BigDecimal("1125.5000"))
                .build();

        try (Consumer<String, byte[]> consumer = createRawConsumer(BALANCE_UPDATE_TOPIC)) {
            accountEventPublisher.publishTransactionNotificationEvent(event);

            ConsumerRecord<String, byte[]> record = awaitRecordContaining(consumer, BALANCE_UPDATE_TOPIC, reference);

            assertThat(record.key()).isEqualTo("alice@novabank.local");

            Header typeHeader = record.headers().lastHeader("__TypeId__");
            assertThat(typeHeader).isNotNull();
            assertThat(new String(typeHeader.value(), StandardCharsets.UTF_8))
                    .isEqualTo("balanceUpdate");

            String json = new String(record.value(), StandardCharsets.UTF_8);
            Map<String, Object> parsed = JsonPath.read(json, "$");
            // KI-66: matches exact fields populated by AccountBalanceConsumer (currency/transactionStatus omitted as null)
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
            assertThat(parsed).doesNotContainKeys("currency", "transactionStatus");
            assertThat(parsed.get("email")).isEqualTo("alice@novabank.local");
            assertThat(parsed.get("firstName")).isEqualTo("Alice");
            assertThat(parsed.get("accountNumber")).isEqualTo("0010000001");
            assertThat(parsed.get("transactionDirection")).isEqualTo("CREDIT");
            assertThat(parsed.get("reference")).isEqualTo(reference);
            assertThat(parsed.get("description")).isEqualTo("Salary");
            assertThat(parsed.get("amount")).isInstanceOf(Number.class);
            assertThat(new BigDecimal(parsed.get("amount").toString())).isEqualByComparingTo("125.50");
            assertThat(parsed.get("currentBalance")).isInstanceOf(Number.class);
            assertThat(new BigDecimal(parsed.get("currentBalance").toString())).isEqualByComparingTo("1125.5000");
        }
    }

    private Consumer<String, byte[]> createRawConsumer(String topic) {
        Map<String, Object> consumerProps = KafkaTestUtils.consumerProps(
                "user-account-pub-test-" + UUID.randomUUID(),
                "false",
                embeddedKafka
        );
        consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");

        DefaultKafkaConsumerFactory<String, byte[]> cf = new DefaultKafkaConsumerFactory<>(consumerProps);
        Consumer<String, byte[]> consumer = cf.createConsumer();
        embeddedKafka.consumeFromAnEmbeddedTopic(consumer, topic);
        return consumer;
    }

    private ConsumerRecord<String, byte[]> awaitRecordContaining(
            Consumer<String, byte[]> consumer,
            String topic,
            String marker
    ) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadlineNanos) {
            ConsumerRecords<String, byte[]> records = KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(2));
            for (ConsumerRecord<String, byte[]> record : records.records(topic)) {
                String payload = new String(record.value(), StandardCharsets.UTF_8);
                if (payload.contains(marker)) {
                    return record;
                }
            }
        }
        throw new AssertionError("Did not receive Kafka record on topic " + topic + " containing " + marker);
    }
}