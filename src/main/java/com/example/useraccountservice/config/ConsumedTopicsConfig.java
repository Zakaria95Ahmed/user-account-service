package com.example.useraccountservice.config;

import com.novabank.contracts.constants.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Declares the topics this service CONSUMES (same partitions/replicas as the owner service),
 * so KafkaAdmin creates them with the intended partition count before any listener starts.
 * Without this, a consumer that starts first makes the broker auto-create the topic with
 * the broker default (1 partition).
 */
@Configuration
public class ConsumedTopicsConfig {

  @Bean
  public NewTopic consumedAccountBalanceCommandsTopic(
      @Value("${KAFKA_TOPIC_PARTITIONS:3}") int partitions,
      @Value("${KAFKA_TOPIC_REPLICAS:1}") int replicas) {
    return TopicBuilder.name(KafkaTopics.ACCOUNT_BALANCE_COMMANDS)
        .partitions(partitions)
        .replicas(replicas)
        .build();
  }
}