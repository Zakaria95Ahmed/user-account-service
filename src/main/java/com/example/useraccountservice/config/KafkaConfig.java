package com.example.useraccountservice.config;

import com.example.useraccountservice.exceptions.InvalidBalanceCommandException;
import com.novabank.contracts.constants.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.messaging.converter.MessageConversionException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    @Bean
    public NewTopic accountBalanceResultsTopic(
            @Value("${app.kafka.topics.partitions:3}") int partitions,
            @Value("${app.kafka.topics.replicas:1}") int replicas
    ) {
        return TopicBuilder.name(KafkaTopics.ACCOUNT_BALANCE_RESULTS)
                .partitions(partitions)
                .replicas(replicas)
                .build();
    }

    @Bean
    public NewTopic accountBalanceChangedTopic(
            @Value("${app.kafka.topics.partitions:3}") int partitions,
            @Value("${app.kafka.topics.replicas:1}") int replicas
    ) {
        return TopicBuilder.name(KafkaTopics.ACCOUNT_BALANCE_CHANGED)
                .partitions(partitions)
                .replicas(replicas)
                .build();
    }

    @Bean
    public NewTopic userRegisteredTopic(
            @Value("${app.kafka.topics.partitions:3}") int partitions,
            @Value("${app.kafka.topics.replicas:1}") int replicas
    ) {
        return TopicBuilder.name(KafkaTopics.USER_REGISTERED)
                .partitions(partitions)
                .replicas(replicas)
                .build();
    }

    @Bean
    public NewTopic accountBalanceCommandsDltTopic(
            @Value("${app.kafka.topics.partitions:3}") int partitions,
            @Value("${app.kafka.topics.replicas:1}") int replicas
    ) {
        return TopicBuilder.name(KafkaTopics.dlt(KafkaTopics.ACCOUNT_BALANCE_COMMANDS))
                .partitions(partitions)
                .replicas(replicas)
                .build();
    }

    @Bean(name = "outboxKafkaTemplate")
    public KafkaTemplate<String, byte[]> outboxKafkaTemplate(
            @Value("${spring.kafka.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${spring.kafka.producer.properties.max.block.ms:5000}") int maxBlockMs,
            @Value("${spring.kafka.producer.properties.request.timeout.ms:5000}") int requestTimeoutMs,
            @Value("${spring.kafka.producer.properties.delivery.timeout.ms:10000}") int deliveryTimeoutMs
    ) {
        Map<String, Object> props = baseProducerProps(bootstrapServers, maxBlockMs, requestTimeoutMs, deliveryTimeoutMs);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        ProducerFactory<String, byte[]> pf = new DefaultKafkaProducerFactory<>(props);
        return new KafkaTemplate<>(pf);
    }

    @Bean(name = "dltKafkaTemplate")
    public KafkaTemplate<Object, Object> dltKafkaTemplate(
            @Value("${spring.kafka.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${spring.kafka.producer.properties.max.block.ms:5000}") int maxBlockMs,
            @Value("${spring.kafka.producer.properties.request.timeout.ms:5000}") int requestTimeoutMs,
            @Value("${spring.kafka.producer.properties.delivery.timeout.ms:10000}") int deliveryTimeoutMs,
            JsonMapper jsonMapper
    ) {
        Map<String, Object> props = baseProducerProps(bootstrapServers, maxBlockMs, requestTimeoutMs, deliveryTimeoutMs);
        Serializer<Object> keySerializer = (topic, data) -> serializeFlexible(data, jsonMapper);
        Serializer<Object> valueSerializer = (topic, data) -> serializeFlexible(data, jsonMapper);
        ProducerFactory<Object, Object> pf = new DefaultKafkaProducerFactory<>(props, keySerializer, valueSerializer);
        return new KafkaTemplate<>(pf);
    }

    @Bean
    public CommonErrorHandler kafkaErrorHandler(
            @Qualifier("dltKafkaTemplate") KafkaTemplate<Object, Object> dltKafkaTemplate,
            @Value("${app.kafka.consumer.retry.max-attempts:3}") int maxAttempts,
            @Value("${app.kafka.consumer.retry.initial-interval-ms:500}") long initialIntervalMs,
            @Value("${app.kafka.consumer.retry.multiplier:2.0}") double multiplier,
            @Value("${app.kafka.consumer.retry.max-interval-ms:5000}") long maxIntervalMs
    ) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                dltKafkaTemplate,
                (record, ex) -> new TopicPartition(KafkaTopics.dlt(record.topic()), -1)
        );

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(Math.max(0, maxAttempts));
        backOff.setInitialInterval(Math.max(50L, initialIntervalMs));
        backOff.setMultiplier(Math.max(1.0, multiplier));
        backOff.setMaxInterval(Math.max(initialIntervalMs, maxIntervalMs));

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, backOff);
        errorHandler.addNotRetryableExceptions(
                InvalidBalanceCommandException.class,
                DeserializationException.class,
                MessageConversionException.class
        );
        return errorHandler;
    }

    private Map<String, Object> baseProducerProps(
            String bootstrapServers,
            int maxBlockMs,
            int requestTimeoutMs,
            int deliveryTimeoutMs
    ) {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, maxBlockMs);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, requestTimeoutMs);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, Math.max(deliveryTimeoutMs, requestTimeoutMs));
        return props;
    }

    private byte[] serializeFlexible(Object data, JsonMapper jsonMapper) {
        if (data == null) {
            return null;
        }
        if (data instanceof byte[] rawBytes) {
            return rawBytes;
        }
        if (data instanceof String str) {
            return str.getBytes(StandardCharsets.UTF_8);
        }
        return jsonMapper.writeValueAsBytes(data);
    }
}
