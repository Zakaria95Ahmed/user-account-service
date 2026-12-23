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
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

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
        // Do NOT override spring.liquibase.contexts -> exercises production default ('prod')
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

        // Phase 1a + Phase 2a changesets must be applied in prod context; dev/test opening ledger must NOT run
        List<String> executedIds = jdbcTemplate.queryForList("SELECT id FROM databasechangelog", String.class);
        assertThat(executedIds).contains(
                "2025-01-004-create-refresh-tokens-table",
                "2025-01-005-create-processed-events-table",
                "2025-01-005-create-ledger-entries-table",
                "2025-01-005-create-outbox-table"
        );
        assertThat(executedIds).doesNotContain(
                "2025-01-003-seed-dev-test-users-and-accounts",
                "2025-01-006-seed-dev-test-opening-ledger"
        );

        List<String> refreshColumns = jdbcTemplate.queryForList(
                """
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'refresh_tokens'
                """,
                String.class
        );
        assertThat(refreshColumns).containsExactlyInAnyOrder(
                "id", "user_id", "family_id", "token_hash", "expires_at", "revoked_at", "replaced_by", "created_at"
        );

        List<String> ledgerColumns = jdbcTemplate.queryForList(
                """
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'ledger_entries'
                """,
                String.class
        );
        assertThat(ledgerColumns).containsExactlyInAnyOrder(
                "id", "command_id", "transaction_reference", "account_number",
                "direction", "amount", "balance_after", "currency", "initiated_by", "created_at"
        );

        List<String> outboxColumns = jdbcTemplate.queryForList(
                """
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'outbox'
                """,
                String.class
        );
        assertThat(outboxColumns).containsExactlyInAnyOrder(
                "id", "topic", "message_key", "type_id", "payload",
                "created_at", "published_at", "attempts", "last_error"
        );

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
    void databaseConstraintsEnforceLowercaseEmailCurrencyNonNegativeBalanceAndUniqueRefreshTokenHash() {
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

        User admin = userRepository.findByEmail("admin@novabank.local").orElseThrow();
        Long userId = admin.getId();
        String adminAccNum = accountRepository.findByUser(admin).orElseThrow().getAccountNumber();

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

        // Phase 1a: refresh_tokens unique token_hash constraint
        String hash = "a".repeat(64);
        Timestamp expiresAt = Timestamp.from(Instant.now().plusSeconds(3600));
        jdbcTemplate.update(
                "INSERT INTO refresh_tokens (user_id, family_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
                userId, UUID.randomUUID().toString(), hash, expiresAt
        );
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO refresh_tokens (user_id, family_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
                userId, UUID.randomUUID().toString(), hash, expiresAt
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Phase 2a: ledger_entries unique (command_id, account_number, direction) and direction CHECK constraints
        String cmdId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                """
                INSERT INTO ledger_entries (command_id, transaction_reference, account_number, direction,
                                            amount, balance_after, currency, initiated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                cmdId, "DEP-CHK-1", adminAccNum, "CREDIT",
                new BigDecimal("10.0000"), new BigDecimal("10.0000"), "USD", "admin@novabank.local"
        );
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO ledger_entries (command_id, transaction_reference, account_number, direction,
                                            amount, balance_after, currency, initiated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                cmdId, "DEP-CHK-1", adminAccNum, "CREDIT",
                new BigDecimal("10.0000"), new BigDecimal("10.0000"), "USD", "admin@novabank.local"
        )).isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO ledger_entries (command_id, transaction_reference, account_number, direction,
                                            amount, balance_after, currency, initiated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID().toString(), "DEP-CHK-2", adminAccNum, "INVALID_DIR",
                new BigDecimal("10.0000"), new BigDecimal("10.0000"), "USD", "admin@novabank.local"
        )).isInstanceOf(DataIntegrityViolationException.class);
    }
}
