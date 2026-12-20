package com.example.useraccountservice.config;

import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.Role;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.enums.AccountType;
import com.example.useraccountservice.enums.Currency;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.RoleRepository;
import com.example.useraccountservice.repository.UserRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

@Component
@RequiredArgsConstructor
@Slf4j
public class BootstrapAdminInitializer implements ApplicationRunner {

    private static final long BOOTSTRAP_ADVISORY_LOCK_KEY = 88421001L;

    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final AccountRepository accountRepository;
    private final PasswordEncoder passwordEncoder;
    private final EntityManager entityManager;

    @Value("${app.bootstrap.admin.email:}")
    private String bootstrapEmail;

    @Value("${app.bootstrap.admin.password:}")
    private String bootstrapPassword;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        bootstrapIfNeeded(this.bootstrapEmail, this.bootstrapPassword);
    }

    @Transactional
    public void bootstrapIfNeeded(String email, String password) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            return;
        }

        // Acquire transaction-scoped PostgreSQL advisory lock on the active JPA connection
        // so concurrent service startups create at most one bootstrap ADMIN cleanly.
        entityManager.createNativeQuery(
                        "SELECT 1 FROM pg_advisory_xact_lock(CAST(" + BOOTSTRAP_ADVISORY_LOCK_KEY + " AS BIGINT))"
                )
                .getSingleResult();

        if (userRepository.countByRoleName("ADMIN") > 0) {
            return;
        }

        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        if (userRepository.existsByEmail(normalizedEmail)) {
            log.warn("Admin bootstrap skipped because a user with the configured email already exists");
            return;
        }

        Role adminRole = roleRepository.findByName("ADMIN")
                .orElseThrow(() -> new IllegalStateException("Required role ADMIN is missing from database"));

        User adminUser = User.builder()
                .email(normalizedEmail)
                .password(passwordEncoder.encode(password))
                .firstName("System")
                .lastName("Administrator")
                .enabled(true)
                .roles(Set.of(adminRole))
                .build();

        User savedAdmin = userRepository.save(adminUser);

        Account adminAccount = Account.builder()
                .accountNumber(generateUniqueAccountNumber())
                .balance(BigDecimal.ZERO.setScale(4))
                .currency(Currency.USD)
                .accountType(AccountType.SAVINGS)
                .accountStatus(AccountStatus.ACTIVE)
                .user(savedAdmin)
                .build();

        accountRepository.save(adminAccount);
        log.info("Initial ADMIN user bootstrapped successfully");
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