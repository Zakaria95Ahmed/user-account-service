package com.example.useraccountservice;

import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.kafka.service.AccountEventPublisher;
import com.example.useraccountservice.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class Phase0aWebAndSecurityTests {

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
        registry.add("app.bootstrap.admin.email", () -> "admin@novabank.local");
        registry.add("app.bootstrap.admin.password", () -> "StrongBootstrapPass!2026");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @MockitoBean
    private AccountEventPublisher accountEventPublisher;

    @Test
    void registerWithAdminRoleAndRolesArrayAlwaysAssignsCustomerOnly() throws Exception {
        String body = """
                {
                  "email": "PrivilegeTest@NovaBank.Local",
                  "password": "ValidPassword123!",
                  "firstName": "Test",
                  "lastName": "User",
                  "role": "ADMIN",
                  "roles": ["ADMIN"]
                }
                """;

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.statusCode").value(201))
                .andExpect(jsonPath("$.data.user.email").value("privilegetest@novabank.local"))
                .andExpect(jsonPath("$.data.user.roles", hasSize(1)))
                .andExpect(jsonPath("$.data.user.roles[0].name").value("CUSTOMER"));

        User saved = userRepository.findByEmail("privilegetest@novabank.local").orElseThrow();
        assertThat(saved.getRoles()).extracting("name").containsExactly("CUSTOMER");
    }

    @Test
    void registerRejectsInvalidEmailShortPasswordMissingPasswordAndTooLongUtf8Password() throws Exception {
        // Invalid email + short password
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"not-an-email","password":"x","firstName":"X"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.statusCode").value(400))
                .andExpect(jsonPath("$.data.email").exists())
                .andExpect(jsonPath("$.data.password").exists());

        // Missing password
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"nopass@novabank.local","firstName":"X"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.statusCode").value(400))
                .andExpect(jsonPath("$.data.password").exists());

        // > 72 ASCII bytes (73 bytes)
        String longPassword = "a".repeat(73);
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"longpass@novabank.local\",\"password\":\"" + longPassword + "\",\"firstName\":\"X\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.statusCode").value(400))
                .andExpect(jsonPath("$.data.password").exists());

        // 37 chars but 74 UTF-8 bytes (> 72-byte BCrypt limit) -> rejected by Bean Validation
        String multiByteLongPassword = "\u00e9".repeat(37);
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"utf8long@novabank.local\",\"password\":\"" + multiByteLongPassword + "\",\"firstName\":\"X\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.statusCode").value(400))
                .andExpect(jsonPath("$.data.password").exists());
    }

    @Test
    void loginAsSeededAliceReturns200AndAllowsGetMyProfile() throws Exception {
        String token = loginAndGetToken("alice@novabank.local", "password");

        mockMvc.perform(get("/api/users/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.user.email").value("alice@novabank.local"))
                .andExpect(jsonPath("$.data.account.accountNumber").value("0010000001"))
                .andExpect(jsonPath("$.data.account.balance").value("1000.0000"))
                .andExpect(jsonPath("$.data.account.createdAt", containsString("Z")));
    }

    @Test
    void loginAsBootstrapAdminAllowsGetAllUsers() throws Exception {
        String adminToken = loginAndGetToken("admin@novabank.local", "StrongBootstrapPass!2026");

        mockMvc.perform(get("/api/users/admin/all")
                        .param("page", "0")
                        .param("size", "10")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.content").isArray())
                .andExpect(jsonPath("$.data.page.size").value(10))
                .andExpect(jsonPath("$.data.page.number").value(0));
    }

    @Test
    void loginWithUnknownEmailAndWrongPasswordReturnIdenticalStatusAndMessage() throws Exception {
        MvcResult unknownEmailResult = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"nobody@novabank.local","password":"WrongPassword123!"}
                                """))
                .andExpect(status().isBadRequest())
                .andReturn();

        MvcResult wrongPasswordResult = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@novabank.local","password":"WrongPassword123!"}
                                """))
                .andExpect(status().isBadRequest())
                .andReturn();

        String unknownBody = unknownEmailResult.getResponse().getContentAsString();
        String wrongPassBody = wrongPasswordResult.getResponse().getContentAsString();

        assertThat(unknownEmailResult.getResponse().getStatus())
                .isEqualTo(wrongPasswordResult.getResponse().getStatus());
        assertThat((Integer) JsonPath.read(unknownBody, "$.statusCode"))
                .isEqualTo((Integer) JsonPath.read(wrongPassBody, "$.statusCode"));
        assertThat((String) JsonPath.read(unknownBody, "$.message"))
                .isEqualTo((String) JsonPath.read(wrongPassBody, "$.message"));
    }

    @Test
    void customerTokenOnAdminEndpointReturns403() throws Exception {
        String aliceToken = loginAndGetToken("alice@novabank.local", "password");

        mockMvc.perform(get("/api/users/admin/all")
                        .header("Authorization", "Bearer " + aliceToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.statusCode").value(403));
    }

    @Test
    void missingTokenOnProtectedEndpointReturns401() throws Exception {
        mockMvc.perform(get("/api/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.statusCode").value(401));
    }

    @Test
    void invalidTokenOnProtectedEndpointReturns401() throws Exception {
        mockMvc.perform(get("/api/users/me")
                        .header("Authorization", "Bearer invalid.jwt.token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.statusCode").value(401));
    }

    @Test
    void unknownPathWhenAuthenticatedReturns404() throws Exception {
        String aliceToken = loginAndGetToken("alice@novabank.local", "password");

        mockMvc.perform(get("/api/nope")
                        .header("Authorization", "Bearer " + aliceToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.statusCode").value(404));
    }

    @Test
    void unexposedActuatorEndpointReturns404() throws Exception {
        mockMvc.perform(get("/actuator/env"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.statusCode").value(404));
    }

    @Test
    void malformedJsonBodyReturns400() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.statusCode").value(400));
    }

    private String loginAndGetToken(String email, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn();

        return JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
    }
}
