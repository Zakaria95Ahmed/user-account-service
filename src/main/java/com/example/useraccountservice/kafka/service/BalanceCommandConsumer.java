package com.example.useraccountservice.kafka.service;

import com.example.useraccountservice.service.impl.BalanceCommandHandler;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.events.BalanceCommand;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class BalanceCommandConsumer {

    private final BalanceCommandHandler balanceCommandHandler;

    @KafkaListener(topics = KafkaTopics.ACCOUNT_BALANCE_COMMANDS, groupId = "account-group")
    public void onBalanceCommand(BalanceCommand command) {
        balanceCommandHandler.handle(command);
    }
}
