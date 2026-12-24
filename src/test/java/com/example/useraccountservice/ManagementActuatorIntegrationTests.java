package com.example.useraccountservice;

import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.security.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class ManagementActuatorIntegrationTests {

    private static final int CLOSED_REDIS_PORT = allocateClosedPort();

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
        // Redis unreachable -> proves Redis is excluded from health/readiness probes
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> CLOSED_REDIS_PORT);
        registry.add("spring.data.redis.connect-timeout", () -> "250ms");
        registry.add("spring.data.redis.timeout", () -> "250ms");
    }

    @LocalServerPort
    private int serverPort;

    @LocalManagementPort
    private int managementPort;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private UserRepository userRepository;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void managementPortExposesHealthInfoAndProbesWithoutAuthEvenWhenRedisIsDown() throws Exception {
        assertThat(managementPort).isNotEqualTo(serverPort);

        HttpResponse<String> health = get("/actuator/health", null);
        HttpResponse<String> info = get("/actuator/info", null);
        HttpResponse<String> liveness = get("/actuator/health/liveness", null);
        HttpResponse<String> readiness = get("/actuator/health/readiness", null);

        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"status\":\"UP\"");
        assertThat(info.statusCode()).isEqualTo(200);
        assertThat(liveness.statusCode()).isEqualTo(200);
        assertThat(readiness.statusCode()).isEqualTo(200);
    }

    @Test
    void managementPortReturns404ForUnexposedEnvEndpointWithAdminTokenAnd401WithoutAuth() throws Exception {
        User admin = userRepository.findByEmail("admin@novabank.local").orElseThrow();
        String adminToken = jwtService.generateAccessToken(admin.getId(), admin.getEmail(), List.of("ADMIN"));

        HttpResponse<String> withAdmin = get("/actuator/env", "Bearer " + adminToken);
        HttpResponse<String> withoutAuth = get("/actuator/env", null);

        assertThat(withAdmin.statusCode()).isEqualTo(404);
        assertThat(withoutAuth.statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> get(String path, String authHeader) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + managementPort + path))
                .timeout(Duration.ofSeconds(5))
                .GET();
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int allocateClosedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @org.junit.jupiter.api.Test
    void prometheusEndpointOnManagementPortExposesMetricsWithoutAuth(
            @org.springframework.beans.factory.annotation.Autowired org.springframework.core.env.Environment environment)
            throws Exception {
        Integer managementPort = environment.getProperty("local.management.port", Integer.class);
        org.junit.jupiter.api.Assertions.assertNotNull(managementPort, "management port was not resolved");
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .build();
        java.net.http.HttpRequest request = java.net.http.HttpRequest
                .newBuilder(java.net.URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus"))
                .GET()
                .build();
        java.net.http.HttpResponse<String> response =
                client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        org.junit.jupiter.api.Assertions.assertEquals(200, response.statusCode());
        org.junit.jupiter.api.Assertions.assertTrue(response.body().contains("jvm_memory_used_bytes"),
                "jvm metrics are missing from the prometheus output");
        org.junit.jupiter.api.Assertions.assertTrue(response.body().contains("application=\""),
                "the application tag is missing from the prometheus output");
    }
}