package com.example.useraccountservice.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.novabank.contracts.constants.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;

class ConsumedTopicsConfigTests {

  @Test
  void consumedTopicsAreDeclaredWithConfiguredPartitionsAndReplicas() {
    ConsumedTopicsConfig config = new ConsumedTopicsConfig();
    NewTopic t1 = config.consumedAccountBalanceCommandsTopic(3, 1);
    assertEquals(KafkaTopics.ACCOUNT_BALANCE_COMMANDS, t1.name());
    assertEquals(3, t1.numPartitions());
    assertEquals((short) 1, t1.replicationFactor());
  }
}