package com.example.useraccountservice.service.impl;

import com.example.useraccountservice.dto.*;
import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.Role;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.enums.AccountType;
import com.example.useraccountservice.exceptions.BadRequestException;
import com.example.useraccountservice.kafka.service.AccountEventPublisher;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.RoleRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.security.JwtService;
import com.example.useraccountservice.service.AuthService;
import com.novabank.contracts.enums.Currency;
import com.novabank.contracts.events.UserRegistrationEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.modelmapper.ModelMapper;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

@Service
@Slf4j
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private static final int BCRYPT_MAX_PASSWORD_BYTES = 72;
    private static final String INVALID_CREDENTIALS_MESSAGE = "Invalid email or password";
    private static final String DUMMY_BCRYPT_HASH =
            "$2a$10$dXJ3SW6G7P50lGmMkkmwe.20cQQubK3.HZWzG3YB1tlRy.fqvM/BG";

    private final UserRepository userRepository;
    private final AccountRepository accountRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final ModelMapper modelMapper;
    private final AccountEventPublisher accountEventPublisher;

    @Override
    @Transactional
    public ApiResponse<AuthResponse> registerUser(RegistrationRequest registrationRequest) {
        String normalizedEmail = registrationRequest.getEmail().trim().toLowerCase(Locale.ROOT);

        if (registrationRequest.getPassword().getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_PASSWORD_BYTES) {
            throw new BadRequestException("Password must be at most 72 bytes");
        }

        if (userRepository.existsByEmail(normalizedEmail)) {
            throw new BadRequestException("Account already exist for this email");
        }

        // Security: self-registration ALWAYS assigns CUSTOMER; any client-supplied role is ignored.
        Role customerRole = roleRepository.findByName("CUSTOMER")
                .orElseThrow(() -> new IllegalStateException("Required role CUSTOMER is missing from database"));

        Set<Role> roles = new HashSet<>();
        roles.add(customerRole);

        String trimmedFirstName = registrationRequest.getFirstName().trim();
        String trimmedLastName = registrationRequest.getLastName() != null
                ? registrationRequest.getLastName().trim()
                : null;

        User userToSave = User.builder()
                .email(normalizedEmail)
                .password(passwordEncoder.encode(registrationRequest.getPassword()))
                .firstName(trimmedFirstName)
                .lastName(trimmedLastName)
                .enabled(true)
                .roles(roles)
                .build();

        User savedUser = userRepository.save(userToSave);

        String accountNumber = generateUniqueAccountNumber();

        Account accountToSaveToDb = Account.builder()
                .accountNumber(accountNumber)
                .balance(BigDecimal.ZERO.setScale(4))
                .currency(Currency.USD)
                .accountType(AccountType.SAVINGS)
                .accountStatus(AccountStatus.ACTIVE)
                .user(savedUser)
                .build();

        accountRepository.save(accountToSaveToDb);

        // Note: Outbox pattern replaces direct Kafka publish in Phase 2.
        // KI-61: bankName passed explicitly; @Builder.Default on nova-contracts does not change runtime behavior.
        UserRegistrationEvent userRegistrationEvent = UserRegistrationEvent.builder()
                .email(savedUser.getEmail())
                .firstName(savedUser.getFirstName())
                .lastName(savedUser.getLastName())
                .accountNumber(accountNumber)
                .bankName("NOVA BANK")
                .build();

        accountEventPublisher.publishedUserRegistrationEvent(userRegistrationEvent);

        UserDTO userDTO = modelMapper.map(savedUser, UserDTO.class);

        AuthResponse authResponse = AuthResponse.builder()
                .user(userDTO)
                .build();

        return new ApiResponse<>(HttpStatus.CREATED.value(), "User account created successfully", authResponse);
    }

    @Override
    @Transactional(readOnly = true)
    public ApiResponse<AuthResponse> loginUser(LoginRequest loginRequest) {
        String normalizedEmail = loginRequest.getEmail().trim().toLowerCase(Locale.ROOT);
        String rawPassword = loginRequest.getPassword();

        if (rawPassword.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_PASSWORD_BYTES) {
            throw new BadRequestException(INVALID_CREDENTIALS_MESSAGE);
        }

        Optional<User> userOpt = userRepository.findByEmail(normalizedEmail);
        if (userOpt.isEmpty()) {
            // Equalize timing for unknown emails vs wrong passwords (no user enumeration)
            passwordEncoder.matches(rawPassword, DUMMY_BCRYPT_HASH);
            throw new BadRequestException(INVALID_CREDENTIALS_MESSAGE);
        }

        User user = userOpt.get();
        if (!passwordEncoder.matches(rawPassword, user.getPassword())) {
            throw new BadRequestException(INVALID_CREDENTIALS_MESSAGE);
        }
        if (!user.isEnabled()) {
            throw new BadRequestException("User is disabled");
        }

        List<String> roles = user.getRoles().stream()
                .map(Role::getName)
                .toList();

        String token = jwtService.generateToken(user.getEmail(), roles);

        UserDTO userDTO = modelMapper.map(user, UserDTO.class);

        AuthResponse authResponse = AuthResponse.builder()
                .token(token)
                .user(userDTO)
                .build();

        return new ApiResponse<>(
                HttpStatus.OK.value(),
                "login successful",
                authResponse
        );
    }

    private String generateUniqueAccountNumber() {
        String accountNumber;
        ThreadLocalRandom random = ThreadLocalRandom.current();

        do {
            int randomPart = random.nextInt(100_000_000);
            accountNumber = String.format("00%08d", randomPart);
        } while (accountRepository.existsByAccountNumber(accountNumber));

        return accountNumber;
    }
}