package com.example.useraccountservice.service.impl;

import com.example.useraccountservice.dto.*;
import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.exceptions.BadRequestException;
import com.example.useraccountservice.exceptions.NotFoundException;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.RefreshTokenRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.security.JwtService;
import com.example.useraccountservice.security.TokenDenylist;
import com.example.useraccountservice.service.UserService;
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

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class UserServiceImpl implements UserService {

    private final UserRepository userRepository;
    private final AccountRepository accountRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TokenDenylist tokenDenylist;
    private final JwtService jwtService;
    private final ModelMapper modelMapper;

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<UserWithAccountDTO> getMyDetails() {
        String email = Objects.requireNonNull(SecurityContextHolder.getContext().getAuthentication())
                .getName()
                .trim()
                .toLowerCase(Locale.ROOT);

        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new NotFoundException("User Not Found"));

        Account account = accountRepository.findByUser(user)
                .orElseThrow(() -> new NotFoundException("No Account For you"));

        UserWithAccountDTO userWithAccountDTO = mapToUserWithAccount(user, account);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Profile retrieved",
                userWithAccountDTO
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<UserWithAccountDTO> searchUser(String email, String accountNumber) {
        log.info("Searching for a user");

        User user;
        Account account;

        if (email != null && !email.isBlank()) {
            String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
            user = userRepository.findByEmail(normalizedEmail)
                    .orElseThrow(() -> new NotFoundException("User with email not found"));

            account = accountRepository.findByUser(user)
                    .orElseThrow(() -> new NotFoundException("No Account For you"));
        } else if (accountNumber != null && !accountNumber.isBlank()) {
            account = accountRepository.findByAccountNumber(accountNumber)
                    .orElseThrow(() -> new NotFoundException("No Account For you"));
            user = account.getUser();
        } else {
            throw new BadRequestException("An Email or Account Number is Required");
        }

        UserWithAccountDTO userWithAccountDTO = mapToUserWithAccount(user, account);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Profile retrieved successfully",
                userWithAccountDTO
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<Page<UserDTO>> getAllUser(String roleName, Pageable pageable) {
        log.info("Getting all users");

        Pageable sortedPageable = PageRequest.of(
                pageable.getPageNumber(),
                pageable.getPageSize(),
                Sort.by("createdAt").descending()
        );

        Page<User> userPage;
        if (roleName != null && !roleName.isBlank()) {
            userPage = userRepository.findByRoleName(roleName.trim().toUpperCase(Locale.ROOT), sortedPageable);
        } else {
            userPage = userRepository.findAll(sortedPageable);
        }

        Page<UserDTO> dtoPage = userPage.map(user -> modelMapper.map(user, UserDTO.class));
        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Users fetched successfully",
                dtoPage
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<UserStatisticsDTO> getUserStatistics() {
        long total = userRepository.count();
        long enabled = userRepository.countByEnabledTrue();
        long totalAccounts = accountRepository.count();
        double averageAccounts = total == 0 ? 0.0 : (double) totalAccounts / total;

        UserStatisticsDTO stats = UserStatisticsDTO.builder()
                .totalUsers(total)
                .activeUsers(enabled)
                .inactiveUsers(total - enabled)
                .totalAccounts(totalAccounts)
                .averageAccountPerUser(averageAccounts)
                .customersCount(userRepository.countByRoleName("CUSTOMER"))
                .adminsCount(userRepository.countByRoleName("ADMIN"))
                .build();

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "Statistics fetched successfully",
                stats
        );
    }

    @Override
    @Transactional
    public ApiResponse<String> toggleUserStatus(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException("User with ID Not Found"));

        user.setEnabled(!user.isEnabled());
        userRepository.save(user);

        if (!user.isEnabled()) {
            refreshTokenRepository.revokeAllActiveByUserId(user.getId(), Instant.now());
            tokenDenylist.denyUser(user.getId(), jwtService.getAccessTokenTtl());
        } else {
            tokenDenylist.clearUserDenial(user.getId());
        }

        String status = user.isEnabled() ? "Enabled" : "Disabled";
        log.info("User status changed to {}", status);

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "User Status Changed to: " + status,
                null
        );
    }

    private UserWithAccountDTO mapToUserWithAccount(User user, Account account) {
        AccountDTO accountDTO = modelMapper.map(account, AccountDTO.class);
        accountDTO.setOwnerEmail(user.getEmail());
        return UserWithAccountDTO.builder()
                .user(modelMapper.map(user, UserDTO.class))
                .account(accountDTO)
                .build();
    }
}