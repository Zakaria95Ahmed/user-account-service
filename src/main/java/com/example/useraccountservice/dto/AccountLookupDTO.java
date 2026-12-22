package com.example.useraccountservice.dto;

import com.example.useraccountservice.enums.AccountStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.novabank.contracts.enums.Currency;
import lombok.*;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AccountLookupDTO {

    private String accountNumber;
    private String maskedOwnerName;
    private Currency currency;
    private AccountStatus accountStatus;
}