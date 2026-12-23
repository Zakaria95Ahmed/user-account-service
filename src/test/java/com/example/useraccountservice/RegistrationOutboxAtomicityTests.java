package com.example.useraccountservice;

import com.example.useraccountservice.entity.OutboxEvent;
import com.example.useraccountservice.dto.RegistrationRequest;
import com.example.useraccountservice.repository.OutboxRepository;
import com.novabank.contracts.constants.KafkaTopics;
import com.novabank.contracts.events.UserRegisteredEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class RegistrationOutboxAtomicityTests {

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

    @Autowired private MockMvc mockMvc;
    @Autowired private OutboxRepository outboxRepository;
    @Autowired private JsonMapper jsonMapper;
    @Autowired private DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void initJdbc() {
        jdbc = new JdbcTemplate(dataSource);
    }

    private static Object valueFor(String name, Class<?> type, String email) {
        String n = name.toLowerCase(Locale.ROOT);
        if (type == String.class) {
            if (n.contains("email")) return email;
            if (n.contains("password")) return "StrongPass!2026x";
            if (n.contains("first")) return "Reg";
            if (n.contains("last")) return "Tester";
            return "Value";
        }
        if (type.isEnum()) {
            return type.getEnumConstants()[0];
        }
        return null;
    }

    private String registrationJson(String email) {
        Map<String, Object> body = new LinkedHashMap<>();
        Class<?> type = RegistrationRequest.class;
        if (type.isRecord()) {
            for (RecordComponent c : type.getRecordComponents()) {
                Object v = valueFor(c.getName(), c.getType(), email);
                if (v != null) body.put(c.getName(), v);
            }
        } else {
            for (Field f : type.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) continue;
                Object v = valueFor(f.getName(), f.getType(), email);
                if (v != null) body.put(f.getName(), v);
            }
        }
        return jsonMapper.writeValueAsString(body);
    }

    private List<String> accountNumbersOf(String email) {
        return jdbc.queryForList("SELECT a.account_number FROM accounts a JOIN users u ON u.id = a.user_id WHERE LOWER(u.email) = ?",
                String.class, email);
    }

    private int userCount(String email) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE LOWER(email) = ?", Integer.class, email);
    }

    private int registerStatus(String email) {
        try {
            return mockMvc.perform(post("/api/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(registrationJson(email)))
                    .andReturn().getResponse().getStatus();
        } catch (Exception e) {
            return 599;
        }
    }

    @Test
    void registrationWritesUserAccountAndUserRegisteredEventInOneTransaction() throws Exception {
        String email = "reg-ok-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registrationJson(email)))
                .andExpect(status().isCreated());

        List<String> accounts = accountNumbersOf(email);
        assertThat(accounts).hasSize(1);
        List<OutboxEvent> rows = outboxRepository.findByMessageKeyOrderByCreatedAtAsc(email);
        assertThat(rows).hasSize(1);
        OutboxEvent row = rows.get(0);
        assertThat(row.getTopic()).isEqualTo(KafkaTopics.USER_REGISTERED);
        assertThat(row.getTypeId()).isEqualTo("userRegisteredV2");
        assertThat(row.getPublishedAt()).isNull();
        UserRegisteredEvent ev = jsonMapper.readValue(row.getPayload(), UserRegisteredEvent.class);
        assertThat(ev.getEmail()).isEqualTo(email);
        assertThat(ev.getAccountNumber()).isEqualTo(accounts.get(0));
        assertThat(ev.getBankName()).isEqualTo("NOVA BANK");
        assertThat(ev.getEventId()).isNotBlank();
    }

    @Test
    void outboxFailureDuringRegistrationRollsBackUserAndAccount() {
        String email = "reg-fail-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        jdbc.execute("CREATE OR REPLACE FUNCTION test_fail_user_registered_outbox() RETURNS trigger AS $$ BEGIN "
                + "IF NEW.topic = 'user.registered' THEN RAISE EXCEPTION 'injected outbox failure'; END IF; RETURN NEW; END; $$ LANGUAGE plpgsql");
        jdbc.execute("CREATE TRIGGER trg_test_fail_outbox BEFORE INSERT ON outbox "
                + "FOR EACH ROW EXECUTE FUNCTION test_fail_user_registered_outbox()");
        int failedStatus;
        try {
            failedStatus = registerStatus(email);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS trg_test_fail_outbox ON outbox");
        }
        assertThat(failedStatus).isGreaterThanOrEqualTo(500);
        assertThat(userCount(email)).isZero();
        assertThat(accountNumbersOf(email)).isEmpty();
        assertThat(outboxRepository.findByMessageKeyOrderByCreatedAtAsc(email)).isEmpty();

        assertThat(registerStatus(email)).isEqualTo(201);
        assertThat(userCount(email)).isEqualTo(1);
        assertThat(accountNumbersOf(email)).hasSize(1);
        assertThat(outboxRepository.findByMessageKeyOrderByCreatedAtAsc(email)).hasSize(1);
    }
}
