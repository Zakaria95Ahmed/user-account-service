package com.example.useraccountservice;

import com.example.useraccountservice.dto.UserStatisticsDTO;
import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.RoleRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class LiquibaseProdContextTests {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.liquibase.user", postgres::getUsername);
        registry.add("spring.liquibase.password", postgres::getPassword);
        // Do NOT override spring.liquibase.contexts -> exercises production default ('prod'),
        // ensuring 'dev or test' seed changesets are filtered out.
        registry.add("app.bootstrap.admin.email", () -> "Admin@NovaBank.Local");
        registry.add("app.bootstrap.admin.password", () -> "StrongBootstrapPass!2026");
    }

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private UserService userService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void prodContextAppliesSchemaReferenceRolesAndBootstrapAdminWithoutSeedUsers() {
        assertThat(roleRepository.findByName("CUSTOMER")).isPresent();
        assertThat(roleRepository.findByName("ADMIN")).isPresent();

        // Dev/test seed users must NOT exist in production default context
        assertThat(userRepository.findByEmail("alice@novabank.local")).isEmpty();
        assertThat(userRepository.findByEmail("bob@novabank.local")).isEmpty();

        // Bootstrap admin should be created with normalized lowercase email
        User admin = userRepository.findByEmail("admin@novabank.local").orElseThrow();
        assertThat(admin.isEnabled()).isTrue();
        assertThat(admin.getCreatedAt()).isNotNull();
        assertThat(passwordEncoder.matches("StrongBootstrapPass!2026", admin.getPassword())).isTrue();
        assertThat(admin.getRoles()).extracting("name").containsExactly("ADMIN");

        Account adminAccount = accountRepository.findByUser(admin).orElseThrow();
        assertThat(adminAccount.getBalance()).isEqualByComparingTo(new BigDecimal("0.0000"));
        assertThat(adminAccount.getVersion()).isEqualTo(0L);

        UserStatisticsDTO stats = userService.getUserStatistics().data();
        assertThat(stats.getTotalUsers()).isEqualTo(1L);
        assertThat(stats.getAdminsCount()).isEqualTo(1L);
        assertThat(stats.getAverageAccountPerUser()).isEqualTo(1.0d);
    }

    @Test
    void databaseConstraintsEnforceLowercaseEmailCurrencyAndNonNegativeBalance() {
        // Case-insensitive unique email constraint
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO users (email, password, first_name, enabled) VALUES (?, ?, ?, ?)",
                "admin@novabank.local", "hash", "Dup", true
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Uppercase email violates CHECK (email = LOWER(email))
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO users (email, password, first_name, enabled) VALUES (?, ?, ?, ?)",
                "Mixed@NovaBank.Local", "hash", "Mixed", true
        )).isInstanceOf(DataIntegrityViolationException.class);

        Long userId = userRepository.findByEmail("admin@novabank.local").orElseThrow().getId();

        // Invalid currency 'EURO' violates CHECK constraint
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO accounts (account_number, balance, currency, account_type, account_status, user_id, version) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?)",
                "0099999991", new BigDecimal("10.0000"), "EURO", "SAVINGS", "ACTIVE", userId, 0
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Negative balance violates CHECK (balance >= 0)
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE accounts SET balance = -1.0000 WHERE user_id = ?",
                userId
        )).isInstanceOf(DataIntegrityViolationException.class);
    }
}