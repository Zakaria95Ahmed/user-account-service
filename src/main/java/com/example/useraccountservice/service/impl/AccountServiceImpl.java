package com.example.useraccountservice.service.impl;

import com.example.useraccountservice.dto.AccountDTO;
import com.example.useraccountservice.dto.AccountLookupDTO;
import com.example.useraccountservice.dto.ApiResponse;
import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.exceptions.ForbiddenException;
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
import org.springframework.security.core.Authentication;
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

        enforceOwnerOrAdmin(account);

        AccountDTO accountDTO = toAccountDto(account);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Account Retrieved",
                accountDTO
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<AccountLookupDTO> lookupAccount(String accountNumber) {
        Account account = accountRepository.findByAccountNumber(accountNumber)
                .orElseThrow(() -> new NotFoundException("Account Not Found"));

        User owner = account.getUser();
        String maskedName = owner != null
                ? maskOwnerName(owner.getFirstName(), owner.getLastName())
                : "***";

        AccountLookupDTO lookup = AccountLookupDTO.builder()
                .accountNumber(account.getAccountNumber())
                .maskedOwnerName(maskedName)
                .currency(account.getCurrency())
                .accountStatus(account.getAccountStatus())
                .build();

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Account Lookup Retrieved",
                lookup
        );
    }

    @Override
    @Transactional
    public ApiResponse<AccountDTO> changeAccountStatus(String accountNumber, AccountStatus status) {
        // KI-128: Acquire pessimistic write lock (plus @Version on Account) to serialize safely with concurrent BalanceCommands.
        Account account = accountRepository.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(() -> new NotFoundException("Account Not Found"));

        account.setAccountStatus(status);
        Account savedAccount = accountRepository.saveAndFlush(account);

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

    private void enforceOwnerOrAdmin(Account account) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new ForbiddenException("Access denied");
        }

        boolean isAdmin = authentication.getAuthorities().stream()
                .anyMatch(a -> "ADMIN".equals(a.getAuthority()));
        if (isAdmin) {
            return;
        }

        String callerEmail = authentication.getName() == null
                ? ""
                : authentication.getName().trim().toLowerCase(Locale.ROOT);
        String ownerEmail = (account.getUser() == null || account.getUser().getEmail() == null)
                ? ""
                : account.getUser().getEmail().trim().toLowerCase(Locale.ROOT);

        if (callerEmail.isEmpty() || !callerEmail.equals(ownerEmail)) {
            throw new ForbiddenException("Access denied");
        }
    }

    private String maskOwnerName(String firstName, String lastName) {
        String maskedFirst = maskNamePart(firstName);
        String maskedLast = maskNamePart(lastName);
        if (!maskedFirst.isEmpty() && !maskedLast.isEmpty()) {
            return maskedFirst + " " + maskedLast;
        }
        return !maskedFirst.isEmpty() ? maskedFirst : (!maskedLast.isEmpty() ? maskedLast : "***");
    }

    private String maskNamePart(String part) {
        if (part == null) {
            return "";
        }
        String trimmed = part.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return trimmed.charAt(0) + "***";
    }

    private AccountDTO toAccountDto(Account account) {
        AccountDTO dto = modelMapper.map(account, AccountDTO.class);
        if (account.getUser() != null) {
            dto.setOwnerEmail(account.getUser().getEmail());
        }
        return dto;
    }
}
