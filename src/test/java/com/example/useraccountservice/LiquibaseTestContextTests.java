package com.example.useraccountservice;

import com.example.useraccountservice.dto.AccountDTO;
import com.example.useraccountservice.dto.ApiResponse;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.repository.LedgerEntryRepository;
import com.example.useraccountservice.repository.RefreshTokenRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.service.AccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class LiquibaseTestContextTests {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.liquibase.user", postgres::getUsername);
        registry.add("spring.liquibase.password", postgres::getPassword);
        registry.add("spring.liquibase.contexts", () -> "test");
    }

    @Autowired
    private AccountService accountService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private LedgerEntryRepository ledgerEntryRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Test
    void testContextSeedsDataAndGetAllAccountsPopulatesOwnerEmailWithoutLazyError() {
        assertThat(refreshTokenRepository.count()).isZero();

        ApiResponse<Page<AccountDTO>> response = accountService.getAllAccounts(PageRequest.of(0, 10));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.data().getTotalElements()).isEqualTo(2);
        assertThat(response.data().getContent())
                .extracting(AccountDTO::getOwnerEmail)
                .containsExactlyInAnyOrder("alice@novabank.local", "bob@novabank.local");
        assertThat(response.data().getContent())
                .filteredOn(a -> a.getAccountNumber().equals("0010000001"))
                .first()
                .satisfies(a -> {
                    assertThat(a.getBalance()).isEqualByComparingTo(new BigDecimal("1000.0000"));
                    assertThat(a.getCreatedAt()).isNotNull();
                });

        // KI-125: seeded dev/test accounts reconcile against opening-balance ledger entries
        assertThat(ledgerEntryRepository.sumSignedBalanceByAccountNumber("0010000001"))
                .isEqualByComparingTo("1000.0000");
        assertThat(ledgerEntryRepository.sumSignedBalanceByAccountNumber("0010000002"))
                .isEqualByComparingTo("500.0000");
    }

    @Test
    void seededDevUsersPasswordsMatchExpectedPlaintextWithBCrypt() {
        User alice = userRepository.findByEmail("alice@novabank.local").orElseThrow();
        User bob = userRepository.findByEmail("bob@novabank.local").orElseThrow();

        assertThat(passwordEncoder.matches("password", alice.getPassword())).isTrue();
        assertThat(passwordEncoder.matches("password", bob.getPassword())).isTrue();
        assertThat(alice.getPassword()).isNotEqualTo(bob.getPassword());
    }
}
