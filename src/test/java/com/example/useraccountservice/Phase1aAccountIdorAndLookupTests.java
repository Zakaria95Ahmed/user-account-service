package com.example.useraccountservice;

import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.kafka.service.AccountEventPublisher;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.security.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
    private JwtService jwtService;

    @MockitoBean
    private AccountEventPublisher accountEventPublisher;

    @Test
    void getAccountByNumberAllowsOwnerAndAdminAndRejectsOtherCustomerWith403ApiResponse() throws Exception {
        String aliceToken = tokenFor("alice@novabank.local", List.of("CUSTOMER"));
        String adminToken = tokenFor("admin@novabank.local", List.of("ADMIN"));

        // Owner reading own account -> 200
        mockMvc.perform(get("/api/accounts/0010000001")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.accountNumber").value("0010000001"))
                .andExpect(jsonPath("$.data.balance").value("1000.0000"))
                .andExpect(jsonPath("$.data.ownerEmail").value("alice@novabank.local"));

        // Non-owner reading Bob's account -> 403 ApiResponse (IDOR prevented)
        mockMvc.perform(get("/api/accounts/0010000002")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        // Admin reading Bob's account -> 200
        mockMvc.perform(get("/api/accounts/0010000002")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.accountNumber").value("0010000002"))
                .andExpect(jsonPath("$.data.ownerEmail").value("bob@novabank.local"));
    }

    @Test
    void accountLookupRequiresTokenAndReturnsMaskedOwnerWithoutBalanceOrEmail() throws Exception {
        // Requires authentication
        mockMvc.perform(get("/api/accounts/lookup/0010000002"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.statusCode").value(401));

        // Authenticated non-owner gets masked lookup only (no balance, no email)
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

        mockMvc.perform(get("/api/accounts/admin/all")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));

        mockMvc.perform(patch("/api/accounts/admin/status")
                        .param("accountNumber", "0010000002")
                        .param("status", "FROZEN")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));
    }

    private String tokenFor(String email, List<String> roles) {
        User user = userRepository.findByEmail(email).orElseThrow();
        return jwtService.generateAccessToken(user.getId(), user.getEmail(), roles);
    }
}