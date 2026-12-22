package com.example.useraccountservice;

import com.example.useraccountservice.controller.AdminAccountController;
import com.example.useraccountservice.controller.AdminUserController;
import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.enums.AccountStatus;
import com.example.useraccountservice.kafka.service.AccountEventPublisher;
import com.example.useraccountservice.repository.AccountRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class Phase1aAccountIdorAndLookupTests {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.liquibase.user", postgres::getUsername);
        registry.add("spring.liquibase.password", postgres::getPassword);
        registry.add("spring.liquibase.contexts", () -> "test");
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("app.bootstrap.admin.email", () -> "admin@novabank.local");
        registry.add("app.bootstrap.admin.password", () -> "StrongBootstrapPass!2026");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private AdminUserController adminUserController;

    @Autowired
    private AdminAccountController adminAccountController;

    @MockitoBean
    private AccountEventPublisher accountEventPublisher;

    @BeforeEach
    void restoreSeedState() {
        userRepository.findByEmail("bob@novabank.local").ifPresent(bob -> {
            if (!bob.isEnabled()) {
                bob.setEnabled(true);
                userRepository.saveAndFlush(bob);
            }
        });
        accountRepository.findByAccountNumber("0010000002").ifPresent(acc -> {
            if (acc.getAccountStatus() != AccountStatus.ACTIVE) {
                acc.setAccountStatus(AccountStatus.ACTIVE);
                accountRepository.saveAndFlush(acc);
            }
        });
    }

    @Test
    void getAccountByNumberAllowsOwnerAndAdminAndRejectsOtherCustomerWith403ApiResponse() throws Exception {
        String aliceToken = tokenFor("alice@novabank.local", List.of("CUSTOMER"));
        String adminToken = tokenFor("admin@novabank.local", List.of("ADMIN"));

        mockMvc.perform(get("/api/accounts/0010000001")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.accountNumber").value("0010000001"))
                .andExpect(jsonPath("$.data.balance").value("1000.0000"))
                .andExpect(jsonPath("$.data.ownerEmail").value("alice@novabank.local"));

        mockMvc.perform(get("/api/accounts/0010000002")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        mockMvc.perform(get("/api/accounts/0010000002")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.accountNumber").value("0010000002"))
                .andExpect(jsonPath("$.data.ownerEmail").value("bob@novabank.local"));
    }

    @Test
    void accountLookupRequiresTokenAndReturnsMaskedOwnerWithoutBalanceOrEmail() throws Exception {
        mockMvc.perform(get("/api/accounts/lookup/0010000002"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.statusCode").value(401));

        // Seeded Bob: first_name='Bob', last_name='Customer' -> 'B*** C***'
        String aliceToken = tokenFor("alice@novabank.local", List.of("CUSTOMER"));
        mockMvc.perform(get("/api/accounts/lookup/0010000002")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.accountNumber").value("0010000002"))
                .andExpect(jsonPath("$.data.maskedOwnerName").value("B*** C***"))
                .andExpect(jsonPath("$.data.currency").value("USD"))
                .andExpect(jsonPath("$.data.accountStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.data.balance").doesNotExist())
                .andExpect(jsonPath("$.data.ownerEmail").doesNotExist())
                .andExpect(jsonPath("$.data.email").doesNotExist());
    }

    @Test
    void adminEndpointsEnforceAdminAuthorityWith403ApiResponse() throws Exception {
        String aliceToken = tokenFor("alice@novabank.local", List.of("CUSTOMER"));
        Long bobId = userRepository.findByEmail("bob@novabank.local").orElseThrow().getId();

        // 1) GET /api/users/admin/search
        mockMvc.perform(get("/api/users/admin/search")
                        .param("email", "bob@novabank.local")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        // 2) GET /api/users/admin/all
        mockMvc.perform(get("/api/users/admin/all")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        // 3) GET /api/users/admin/stats
        mockMvc.perform(get("/api/users/admin/stats")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        // 4) PATCH /api/users/admin/toggle-status/{userId}
        mockMvc.perform(patch("/api/users/admin/toggle-status/" + bobId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        // 5) GET /api/accounts/admin/all
        mockMvc.perform(get("/api/accounts/admin/all")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        // 6) PATCH /api/accounts/admin/status
        mockMvc.perform(patch("/api/accounts/admin/status")
                        .param("accountNumber", "0010000002")
                        .param("status", "FROZEN")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));
    }

    @Test
    void allSixAdminEndpointsAllowAdminWith200() throws Exception {
        String adminToken = tokenFor("admin@novabank.local", List.of("ADMIN"));
        Long bobId = userRepository.findByEmail("bob@novabank.local").orElseThrow().getId();

        // 1) GET /api/users/admin/search
        mockMvc.perform(get("/api/users/admin/search")
                        .param("email", "bob@novabank.local")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.user.email").value("bob@novabank.local"));

        // 2) GET /api/users/admin/all
        mockMvc.perform(get("/api/users/admin/all")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.content").isArray());

        // 3) GET /api/users/admin/stats
        mockMvc.perform(get("/api/users/admin/stats")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.totalUsers").isNumber());

        // 4) PATCH /api/users/admin/toggle-status/{userId} (toggle off and restore on)
        mockMvc.perform(patch("/api/users/admin/toggle-status/" + bobId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200));
        mockMvc.perform(patch("/api/users/admin/toggle-status/" + bobId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        // 5) GET /api/accounts/admin/all
        mockMvc.perform(get("/api/accounts/admin/all")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.content").isArray());

        // 6) PATCH /api/accounts/admin/status (freeze and restore active)
        mockMvc.perform(patch("/api/accounts/admin/status")
                        .param("accountNumber", "0010000002")
                        .param("status", "FROZEN")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.accountStatus").value("FROZEN"));
        mockMvc.perform(patch("/api/accounts/admin/status")
                        .param("accountNumber", "0010000002")
                        .param("status", "ACTIVE")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(username = "alice@novabank.local", authorities = {"CUSTOMER"})
    void directControllerInvocationAsCustomerRejectedByPreAuthorizeMethodSecurity() {
        Long bobId = userRepository.findByEmail("bob@novabank.local").orElseThrow().getId();

        assertThatThrownBy(() -> adminUserController.search("bob@novabank.local", null))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> adminUserController.getAllUsers(null, PageRequest.of(0, 10)))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> adminUserController.getStatistics())
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> adminUserController.toggleStatus(bobId))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> adminAccountController.listAllAccounts(PageRequest.of(0, 10)))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> adminAccountController.changeAccountStatus("0010000002", AccountStatus.FROZEN))
                .isInstanceOf(AuthorizationDeniedException.class);
    }

    private String tokenFor(String email, List<String> roles) {
        User user = userRepository.findByEmail(email).orElseThrow();
        return jwtService.generateAccessToken(user.getId(), user.getEmail(), roles);
    }
}