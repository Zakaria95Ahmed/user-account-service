package com.example.useraccountservice.service.impl;

import com.example.useraccountservice.dto.*;
import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.RefreshToken;
import com.example.useraccountservice.entity.Role;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.enums.AccountType;
import com.example.useraccountservice.exceptions.BadRequestException;
import com.example.useraccountservice.exceptions.ForbiddenException;
import com.example.useraccountservice.exceptions.TooManyRequestsException;
import com.example.useraccountservice.exceptions.UnauthorizedException;
import com.example.useraccountservice.outbox.OutboxService;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.RefreshTokenRepository;
import com.example.useraccountservice.repository.RoleRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.security.AuthenticatedUser;
import com.example.useraccountservice.security.HashUtils;
import com.example.useraccountservice.security.JwtService;
import com.example.useraccountservice.security.LoginAttemptStore;
import com.example.useraccountservice.security.TokenDenylist;
import com.example.useraccountservice.service.AuthService;
import com.novabank.contracts.constants.ContractTypeIds;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.enums.Currency;
import com.novabank.contracts.events.UserRegisteredEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.modelmapper.ModelMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Service
@Slf4j
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private static final int BCRYPT_MAX_PASSWORD_BYTES = 72;
    private static final String INVALID_CREDENTIALS_MESSAGE = "Invalid email or password";
    private static final String ACCOUNT_LOCKED_MESSAGE = "Too many failed login attempts. Please try again later.";
    private static final String DUMMY_BCRYPT_HASH =
            "$2a$10$dXJ3SW6G7P50lGmMkkmwe.20cQQubK3.HZWzG3YB1tlRy.fqvM/BG";

    private final UserRepository userRepository;
    private final AccountRepository accountRepository;
    private final RoleRepository roleRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final LoginAttemptStore loginAttemptStore;
    private final TokenDenylist tokenDenylist;
    private final ModelMapper modelMapper;
    private final OutboxService outboxService;

    @Value("${jwt.refresh-expiration:604800000}")
    private long refreshExpirationMs;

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

        // Phase 2a (resolves KI-23): write UserRegisteredEvent to outbox inside the same DB transaction.
        // KI-121: UserRegisteredEvent Kafka key = email.
        UserRegisteredEvent registeredEvent = UserRegisteredEvent.builder()
                .eventId(UUID.randomUUID().toString())
                .email(savedUser.getEmail())
                .firstName(savedUser.getFirstName())
                .lastName(savedUser.getLastName())
                .accountNumber(accountNumber)
                .bankName("NOVA BANK")
                .occurredAt(Instant.now().truncatedTo(ChronoUnit.MICROS))
                .build();

        outboxService.enqueue(
                KafkaTopics.USER_REGISTERED,
                savedUser.getEmail(),
                ContractTypeIds.USER_REGISTERED_V2,
                registeredEvent
        );

        UserDTO userDTO = modelMapper.map(savedUser, UserDTO.class);

        // KI-84: register returns 201 with token=null and no refresh cookie
        AuthResponse authResponse = AuthResponse.builder()
                .user(userDTO)
                .build();

        return new ApiResponse<>(HttpStatus.CREATED.value(), "User account created successfully", authResponse);
    }

    @Override
    @Transactional
    public AuthSessionResult loginUser(LoginRequest loginRequest) {
        String normalizedEmail = loginRequest.getEmail().trim().toLowerCase(Locale.ROOT);
        String emailHash = HashUtils.sha256Hex(normalizedEmail);
        String rawPassword = loginRequest.getPassword();

        // Fail-closed lockout check via Redis (throws 503 if Redis is down, 429 if locked)
        Optional<Long> existingLockout = loginAttemptStore.getLockoutRemainingSeconds(emailHash);
        if (existingLockout.isPresent()) {
            throw new TooManyRequestsException(ACCOUNT_LOCKED_MESSAGE, existingLockout.get());
        }

        if (rawPassword.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_PASSWORD_BYTES) {
            recordFailureOrThrowLockout(emailHash);
            throw new UnauthorizedException(INVALID_CREDENTIALS_MESSAGE);
        }

        Optional<User> userOpt = userRepository.findByEmail(normalizedEmail);
        if (userOpt.isEmpty()) {
            // Equalize timing for unknown emails vs wrong passwords (no user enumeration)
            passwordEncoder.matches(rawPassword, DUMMY_BCRYPT_HASH);
            recordFailureOrThrowLockout(emailHash);
            throw new UnauthorizedException(INVALID_CREDENTIALS_MESSAGE);
        }

        User user = userOpt.get();
        if (!passwordEncoder.matches(rawPassword, user.getPassword())) {
            recordFailureOrThrowLockout(emailHash);
            throw new UnauthorizedException(INVALID_CREDENTIALS_MESSAGE);
        }

        // Password verified: clear failed attempt counter before checking account enabled status
        loginAttemptStore.resetAttempts(emailHash);

        if (!user.isEnabled()) {
            throw new ForbiddenException("User is disabled");
        }

        List<String> roles = user.getRoles().stream()
                .map(Role::getName)
                .toList();

        String accessToken = jwtService.generateAccessToken(user.getId(), user.getEmail(), roles);
        String rawRefreshToken = issueNewRefreshToken(user, UUID.randomUUID().toString());

        UserDTO userDTO = modelMapper.map(user, UserDTO.class);
        AuthResponse authResponse = AuthResponse.builder()
                .token(accessToken)
                .user(userDTO)
                .build();

        ApiResponse<AuthResponse> apiResponse = new ApiResponse<>(
                HttpStatus.OK.value(),
                "login successful",
                authResponse
        );
        return new AuthSessionResult(apiResponse, rawRefreshToken);
    }

    @Override
    @Transactional(noRollbackFor = {UnauthorizedException.class, ForbiddenException.class})
    public AuthSessionResult refreshSession(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new UnauthorizedException("Refresh token is missing");
        }

        String tokenHash = HashUtils.sha256Hex(rawRefreshToken);
        RefreshToken existing = refreshTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(() -> new UnauthorizedException("Invalid refresh token"));

        Instant now = Instant.now();
        Long existingId = existing.getId();
        String familyId = existing.getFamilyId();
        Instant expiresAt = existing.getExpiresAt();
        User user = existing.getUser();
        Long userId = user.getId();
        String userEmail = user.getEmail();
        boolean userEnabled = user.isEnabled();

        // Reuse detection: presenting an already revoked refresh token revokes the entire token family
        if (existing.getRevokedAt() != null) {
            refreshTokenRepository.revokeFamily(familyId, now);
            log.warn("Refresh token reuse detected; revoked token family");
            throw new UnauthorizedException("Refresh token has been revoked");
        }

        if (!expiresAt.isAfter(now)) {
            refreshTokenRepository.revokeIfActive(existingId, now);
            throw new UnauthorizedException("Refresh token has expired");
        }

        if (!userEnabled) {
            refreshTokenRepository.revokeAllActiveByUserId(userId, now);
            throw new ForbiddenException("User is disabled");
        }

        List<String> roles = user.getRoles().stream()
                .map(Role::getName)
                .toList();
        UserDTO userDTO = modelMapper.map(user, UserDTO.class);

        // Conditional single-row revoke BEFORE creating the rotated token (eliminates concurrent refresh race)
        int updated = refreshTokenRepository.revokeIfActive(existingId, now);
        if (updated == 0) {
            refreshTokenRepository.revokeFamily(familyId, now);
            log.warn("Concurrent refresh token reuse detected; revoked token family");
            throw new UnauthorizedException("Refresh token has been revoked");
        }

        String newRawRefreshToken = HashUtils.generateRandomToken256Bit();
        RefreshToken rotated = RefreshToken.builder()
                .user(userRepository.getReferenceById(userId))
                .familyId(familyId)
                .tokenHash(HashUtils.sha256Hex(newRawRefreshToken))
                .expiresAt(now.plusMillis(refreshExpirationMs))
                .createdAt(now)
                .build();
        RefreshToken savedRotated = refreshTokenRepository.saveAndFlush(rotated);

        refreshTokenRepository.setReplacedBy(existingId, savedRotated.getId());

        String newAccessToken = jwtService.generateAccessToken(userId, userEmail, roles);

        AuthResponse authResponse = AuthResponse.builder()
                .token(newAccessToken)
                .user(userDTO)
                .build();

        return new AuthSessionResult(
                new ApiResponse<>(HttpStatus.OK.value(), "Token refreshed successfully", authResponse),
                newRawRefreshToken
        );
    }

    @Override
    @Transactional
    public ApiResponse<Void> logout(String rawRefreshToken, String authorizationHeader) {
        Instant now = Instant.now();

        if (rawRefreshToken != null && !rawRefreshToken.isBlank()) {
            String tokenHash = HashUtils.sha256Hex(rawRefreshToken);
            refreshTokenRepository.findByTokenHash(tokenHash)
                    .ifPresent(rt -> refreshTokenRepository.revokeFamily(rt.getFamilyId(), now));
        }

        if (authorizationHeader != null && authorizationHeader.startsWith("Bearer ")) {
            String accessToken = authorizationHeader.substring(7).trim();
            if (!accessToken.isEmpty()) {
                try {
                    AuthenticatedUser principal = jwtService.parseAndVerifyAccessToken(accessToken);
                    Duration remaining = Duration.between(now, principal.expiresAt());
                    if (!remaining.isZero() && !remaining.isNegative()) {
                        tokenDenylist.denyJti(principal.jti(), remaining);
                    }
                } catch (Exception ex) {
                    // Logout must still succeed and revoke refresh family even if access token is expired/invalid
                    log.debug("Skipped access token denylist on logout (errorType={})", ex.getClass().getSimpleName());
                }
            }
        }

        return new ApiResponse<>(HttpStatus.OK.value(), "Logged out successfully", null);
    }

    private void recordFailureOrThrowLockout(String emailHash) {
        Optional<Long> lockoutSeconds = loginAttemptStore.recordFailedAttempt(emailHash);
        if (lockoutSeconds.isPresent()) {
            throw new TooManyRequestsException(ACCOUNT_LOCKED_MESSAGE, lockoutSeconds.get());
        }
    }

    private String issueNewRefreshToken(User user, String familyId) {
        String rawToken = HashUtils.generateRandomToken256Bit();
        Instant now = Instant.now();
        RefreshToken entity = RefreshToken.builder()
                .user(user)
                .familyId(familyId)
                .tokenHash(HashUtils.sha256Hex(rawToken))
                .expiresAt(now.plusMillis(refreshExpirationMs))
                .createdAt(now)
                .build();
        refreshTokenRepository.save(entity);
        return rawToken;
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
