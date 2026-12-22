package com.example.useraccountservice;

import com.example.useraccountservice.kafka.service.AccountEventPublisher;
import com.example.useraccountservice.repository.RefreshTokenRepository;
import com.example.useraccountservice.security.HashUtils;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class RefreshTokenConcurrencyIntegrationTests {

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
    }

    @LocalServerPort
    private int serverPort;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private AccountEventPublisher accountEventPublisher;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @BeforeEach
    void cleanState() {
        var keys = redisTemplate.keys("*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        refreshTokenRepository.deleteAll();
    }

    @Test
    void concurrentRefreshRequestsWithSameCookieReturnOne200One401AndRevokeEntireFamily() throws Exception {
        HttpResponse<String> loginResp = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + serverPort + "/api/auth/login"))
                        .timeout(Duration.ofSeconds(10))
                        .header(HttpHeaders.CONTENT_TYPE, "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"alice@novabank.local\",\"password\":\"password\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(loginResp.statusCode()).isEqualTo(200);

        String setCookie = loginResp.headers().firstValue(HttpHeaders.SET_COOKIE).orElseThrow();
        String rawRefreshToken = setCookie.split(";")[0].substring("refresh_token=".length());
        String familyId = refreshTokenRepository.findByTokenHash(HashUtils.sha256Hex(rawRefreshToken))
                .orElseThrow()
                .getFamilyId();

        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<HttpResponse<String>> f1 = executor.submit(() -> executeConcurrentRefresh(rawRefreshToken, readyLatch, startLatch));
            Future<HttpResponse<String>> f2 = executor.submit(() -> executeConcurrentRefresh(rawRefreshToken, readyLatch, startLatch));

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            HttpResponse<String> r1 = f1.get(15, TimeUnit.SECONDS);
            HttpResponse<String> r2 = f2.get(15, TimeUnit.SECONDS);

            List<HttpResponse<String>> responses = List.of(r1, r2);
            assertThat(responses)
                    .extracting(HttpResponse::statusCode)
                    .containsExactlyInAnyOrder(200, 401);

            HttpResponse<String> okResp = responses.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow();
            HttpResponse<String> unauthResp = responses.stream().filter(r -> r.statusCode() == 401).findFirst().orElseThrow();

            assertThat((String) JsonPath.read(okResp.body(), "$.data.token")).isNotBlank();
            assertThat(okResp.headers().firstValue(HttpHeaders.SET_COOKIE)).isPresent();

            assertThat(unauthResp.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse(""))
                    .contains("application/json");
            assertThat(unauthResp.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE))
                    .contains("Bearer");
            assertThat((Integer) JsonPath.read(unauthResp.body(), "$.statusCode")).isEqualTo(401);
        }

        // Winning thread's rotated token must also be revoked by the losing thread's reuse detection
        assertThat(refreshTokenRepository.countByFamilyIdAndRevokedAtIsNull(familyId)).isZero();
    }

    private HttpResponse<String> executeConcurrentRefresh(
            String rawRefreshToken,
            CountDownLatch readyLatch,
            CountDownLatch startLatch
    ) throws Exception {
        readyLatch.countDown();
        if (!startLatch.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting for concurrent start barrier");
        }
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + serverPort + "/api/auth/refresh"))
                .timeout(Duration.ofSeconds(10))
                .header(HttpHeaders.COOKIE, "refresh_token=" + rawRefreshToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }
}