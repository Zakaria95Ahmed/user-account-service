package com.example.useraccountservice.service.impl;

import com.example.useraccountservice.dto.AccountDTO;
import com.example.useraccountservice.dto.ApiResponse;
import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.exceptions.NotFoundException;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.service.AccountService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.modelmapper.ModelMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class AccountServiceImpl implements AccountService {

    private final AccountRepository accountRepository;
    private final UserRepository userRepository;
    private final ModelMapper modelMapper;

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<AccountDTO> getMyAccount() {
        log.info("Fetching account for logged in user");
        String userEmail = Objects.requireNonNull(SecurityContextHolder.getContext().getAuthentication())
                .getName()
                .trim()
                .toLowerCase(Locale.ROOT);

        User user = userRepository.findByEmail(userEmail)
                .orElseThrow(() -> new NotFoundException("User Not Found"));

        Account account = accountRepository.findByUser(user)
                .orElseThrow(() -> new NotFoundException("Account Not Found"));

        AccountDTO accountDTO = toAccountDto(account);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Account Retrieved",
                accountDTO
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<AccountDTO> getAccountNumber(String accountNumber) {
        Account account = accountRepository.findByAccountNumber(accountNumber)
                .orElseThrow(() -> new NotFoundException("Account Not Found"));

        AccountDTO accountDTO = toAccountDto(account);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Account Retrieved",
                accountDTO
        );
    }

    @Override
    @Transactional
    public ApiResponse<AccountDTO> changeAccountStatus(String accountNumber, AccountStatus status) {
        Account account = accountRepository.findByAccountNumber(accountNumber)
                .orElseThrow(() -> new NotFoundException("Account Not Found"));

        account.setAccountStatus(status);
        Account savedAccount = accountRepository.save(account);

        AccountDTO accountDTO = toAccountDto(savedAccount);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Account Status Updated Successfully",
                accountDTO
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<Page<AccountDTO>> getAllAccounts(Pageable pageable) {
        Pageable sortedPageable = PageRequest.of(
                pageable.getPageNumber(),
                pageable.getPageSize(),
                Sort.by("createdAt").descending()
        );

        Page<Account> accounts = accountRepository.findAll(sortedPageable);
        Page<AccountDTO> dtoPage = accounts.map(this::toAccountDto);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Accounts Retrieved",
                dtoPage
        );
    }

    private AccountDTO toAccountDto(Account account) {
        AccountDTO dto = modelMapper.map(account, AccountDTO.class);
        if (account.getUser() != null) {
            dto.setOwnerEmail(account.getUser().getEmail());
        }
        return dto;
    }
}