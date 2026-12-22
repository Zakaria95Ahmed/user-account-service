package com.example.useraccountservice;

import com.example.useraccountservice.entity.RefreshToken;
import com.example.useraccountservice.entity.User;
import com.example.useraccountservice.kafka.service.AccountEventPublisher;
import com.example.useraccountservice.repository.RefreshTokenRepository;
import com.example.useraccountservice.repository.UserRepository;
import com.example.useraccountservice.security.HashUtils;
import com.example.useraccountservice.security.JwtKeyProvider;
import com.example.useraccountservice.security.RefreshCookieService;
import com.jayway.jsonpath.JsonPath;
import io.jsonwebtoken.Jwts;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class Phase1aAuthAndRedisIntegrationTests {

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
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JwtKeyProvider jwtKeyProvider;

    @MockitoBean
    private AccountEventPublisher accountEventPublisher;

    @BeforeEach
    void resetState() {
        var keys = redisTemplate.keys("*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        refreshTokenRepository.deleteAll();
        ensureUserEnabled("alice@novabank.local");
        ensureUserEnabled("bob@novabank.local");
    }

    @Test
    void jwksEndpointIsPublicAndExposesPublicKeyOnlyMatchingIssuedTokenKid() throws Exception {
        MvcResult jwksResult = mockMvc.perform(get("/.well-known/jwks.json"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.keys.length()").value(1))
                .andExpect(jsonPath("$.keys[0].kty").value("RSA"))
                .andExpect(jsonPath("$.keys[0].alg").value("RS256"))
                .andExpect(jsonPath("$.keys[0].use").value("sig"))
                .andExpect(jsonPath("$.keys[0].kid").value(jwtKeyProvider.getKid()))
                .andExpect(jsonPath("$.keys[0].n").isNotEmpty())
                .andExpect(jsonPath("$.keys[0].e").isNotEmpty())
                .andExpect(jsonPath("$.keys[0].d").doesNotExist())
                .andExpect(jsonPath("$.keys[0].p").doesNotExist())
                .andExpect(jsonPath("$.keys[0].q").doesNotExist())
                .andReturn();

        String jwksKid = JsonPath.read(jwksResult.getResponse().getContentAsString(), "$.keys[0].kid");
        LoginOutcome login = login("alice@novabank.local", "password");
        String headerJson = decodeSegment(login.accessToken(), 0);
        assertThat((String) JsonPath.read(headerJson, "$.kid")).isEqualTo(jwksKid);
        assertThat((String) JsonPath.read(headerJson, "$.alg")).isEqualTo("RS256");
    }

    @Test
    void protectedEndpointRejectsAlgNoneHs256WithPublicKeyExpiredAndTamperedTokensWith401AndWwwAuthenticate() throws Exception {
        LoginOutcome valid = login("alice@novabank.local", "password");
        long nowSec = Instant.now().getEpochSecond();
        String forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("""
                 {"sub":"alice@novabank.local","userId":1,"roles":["ADMIN"],"iss":"novabank-user-account-service","jti":"%s","iat":%d,"exp":%d}
                 """.formatted(UUID.randomUUID(), nowSec, nowSec + 600)).getBytes(StandardCharsets.UTF_8)
        );

        String algNone = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                + "." + forgedPayload + ".";

        String hsHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String hsInput = hsHeader + "." + forgedPayload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(jwtKeyProvider.getPublicKey().getEncoded(), "HmacSHA256"));
        String hsSig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(hsInput.getBytes(StandardCharsets.UTF_8)));
        String hs256WithPublicKey = hsInput + "." + hsSig;

        String expired = Jwts.builder()
                .header().keyId(jwtKeyProvider.getKid()).and()
                .id(UUID.randomUUID().toString())
                .issuer("novabank-user-account-service")
                .subject("alice@novabank.local")
                .claim("userId", 1L)
                .claim("roles", List.of("CUSTOMER"))
                .issuedAt(Date.from(Instant.now().minusSeconds(120)))
                .expiration(Date.from(Instant.now().minusSeconds(30)))
                .signWith(jwtKeyProvider.getPrivateKey(), Jwts.SIG.RS256)
                .compact();

        String[] parts = valid.accessToken().split("\\.");
        String tampered = parts[0] + "." + forgedPayload + "." + parts[2];

        for (String badToken : List.of(algNone, hs256WithPublicKey, expired, tampered)) {
            mockMvc.perform(get("/api/users/me")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + badToken))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.statusCode").value(401))
                    .andExpect(jsonPath("$.message").value("Unauthorized"));
        }
    }

    @Test
    void fiveConsecutiveFailedLoginsLockOutBothExistingAndUnknownEmailWith429AndRetryAfter() throws Exception {
        for (int i = 1; i <= 4; i++) {
            mockMvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"Bob@NovaBank.Local\",\"password\":\"wrong\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
        }

        MvcResult fifthBob = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@novabank.local\",\"password\":\"wrong\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.statusCode").value(429))
                .andReturn();

        long retryAfter = Long.parseLong(fifthBob.getResponse().getHeader(HttpHeaders.RETRY_AFTER));
        assertThat(retryAfter).isBetween(1L, 900L);

        String bobHash = HashUtils.sha256Hex("bob@novabank.local");
        assertThat(redisTemplate.hasKey("auth:login:lock:" + bobHash)).isTrue();
        assertThat(redisTemplate.keys("*bob@novabank.local*")).isEmpty();

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@novabank.local\",\"password\":\"password\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.statusCode").value(429));

        for (int i = 1; i <= 4; i++) {
            mockMvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"ghost@novabank.local\",\"password\":\"wrong\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"ghost@novabank.local\",\"password\":\"wrong\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.statusCode").value(429));
    }

    @Test
    void successfulLoginResetsFailedAttemptCounterInRedis() throws Exception {
        String aliceHash = HashUtils.sha256Hex("alice@novabank.local");

        for (int i = 1; i <= 4; i++) {
            mockMvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"alice@novabank.local\",\"password\":\"wrong\"}"))
                    .andExpect(status().isUnauthorized());
        }
        assertThat(redisTemplate.opsForValue().get("auth:login:attempts:" + aliceHash)).isEqualTo("4");

        login("alice@novabank.local", "password");
        assertThat(redisTemplate.hasKey("auth:login:attempts:" + aliceHash)).isFalse();

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"alice@novabank.local\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginSetsRefreshCookieWithExpectedAttributesAndRefreshRotatesFromCookieOnly() throws Exception {
        LoginOutcome login = login("alice@novabank.local", "password");

        assertThat(login.setCookieHeader())
                .contains("refresh_token=" + login.rawRefreshToken())
                .contains("HttpOnly")
                .contains("Path=/api/auth")
                .contains("SameSite=Lax")
                .contains("Secure")
                .contains("Max-Age=604800");

        String firstHash = HashUtils.sha256Hex(login.rawRefreshToken());
        RefreshToken firstRow = refreshTokenRepository.findByTokenHash(firstHash).orElseThrow();
        assertThat(firstRow.getTokenHash()).isEqualTo(firstHash).isNotEqualTo(login.rawRefreshToken());
        assertThat(firstRow.getRevokedAt()).isNull();

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + login.rawRefreshToken() + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.statusCode").value(401));

        MvcResult refreshResult = mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, login.rawRefreshToken())))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn();

        String newAccessToken = JsonPath.read(refreshResult.getResponse().getContentAsString(), "$.data.token");
        String newSetCookie = refreshResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        String newRawRefresh = extractCookieValue(newSetCookie);

        assertThat(newAccessToken).isNotEqualTo(login.accessToken());
        assertThat(newRawRefresh).isNotEqualTo(login.rawRefreshToken());

        RefreshToken oldReloaded = refreshTokenRepository.findByTokenHash(firstHash).orElseThrow();
        RefreshToken newRow = refreshTokenRepository.findByTokenHash(HashUtils.sha256Hex(newRawRefresh)).orElseThrow();
        assertThat(oldReloaded.getRevokedAt()).isNotNull();
        assertThat(oldReloaded.getReplacedBy()).isEqualTo(newRow.getId());
        assertThat(newRow.getFamilyId()).isEqualTo(oldReloaded.getFamilyId());
        assertThat(newRow.getRevokedAt()).isNull();

        mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + newAccessToken))
                .andExpect(status().isOk());
    }

    @Test
    void reusingRevokedRefreshTokenRevokesEntireFamilyAndReturns401() throws Exception {
        LoginOutcome login = login("alice@novabank.local", "password");
        String r1 = login.rawRefreshToken();
        String familyId = refreshTokenRepository.findByTokenHash(HashUtils.sha256Hex(r1)).orElseThrow().getFamilyId();

        MvcResult rotatedResult = mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, r1)))
                .andExpect(status().isOk())
                .andReturn();
        String r2 = extractCookieValue(rotatedResult.getResponse().getHeader(HttpHeaders.SET_COOKIE));

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, r1)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.statusCode").value(401));

        assertThat(refreshTokenRepository.countByFamilyIdAndRevokedAtIsNull(familyId)).isZero();

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, r2)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.statusCode").value(401));
    }

    @Test
    void expiredRefreshTokenReturns401AndPersistsRevokedAt() throws Exception {
        User alice = userRepository.findByEmail("alice@novabank.local").orElseThrow();
        String rawExpired = HashUtils.generateRandomToken256Bit();
        String hash = HashUtils.sha256Hex(rawExpired);
        Instant now = Instant.now();

        refreshTokenRepository.saveAndFlush(RefreshToken.builder()
                .user(alice)
                .familyId(UUID.randomUUID().toString())
                .tokenHash(hash)
                .expiresAt(now.minusSeconds(60))
                .createdAt(now.minusSeconds(3600))
                .build());

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, rawExpired)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(401))
                .andExpect(jsonPath("$.message").value("Refresh token has expired"));

        RefreshToken reloaded = refreshTokenRepository.findByTokenHash(hash).orElseThrow();
        assertThat(reloaded.getRevokedAt()).isNotNull();
    }

    @Test
    void unknownRefreshTokenReturns401() throws Exception {
        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, "non-existent-refresh-token-value")))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(401))
                .andExpect(jsonPath("$.message").value("Invalid refresh token"));
    }

    @Test
    void logoutRevokesRefreshFamilyDenylistsAccessTokenJtiAndClearsCookie() throws Exception {
        LoginOutcome login = login("alice@novabank.local", "password");
        String jti = JsonPath.read(decodeSegment(login.accessToken(), 1), "$.jti");

        mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + login.accessToken()))
                .andExpect(status().isOk());

        MvcResult logoutResult = mockMvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, login.rawRefreshToken()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + login.accessToken()))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.statusCode").value(200))
                .andReturn();

        String clearedCookie = logoutResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(clearedCookie)
                .contains("refresh_token=")
                .contains("Max-Age=0")
                .contains("HttpOnly")
                .contains("Path=/api/auth");

        assertThat(redisTemplate.hasKey("denylist:jti:" + jti)).isTrue();

        mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + login.accessToken()))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, login.rawRefreshToken())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void logoutWithoutCookieOrAuthorizationReturns200AndClearsCookie() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/logout"))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.message").value("Logged out successfully"))
                .andReturn();

        String clearedCookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(clearedCookie)
                .contains("refresh_token=")
                .contains("Max-Age=0")
                .contains("HttpOnly")
                .contains("Path=/api/auth");
    }

    @Test
    void disablingUserRevokesAllRefreshTokensDeniesExistingAccessTokenAndRejectsRefresh() throws Exception {
        User alice = userRepository.findByEmail("alice@novabank.local").orElseThrow();
        LoginOutcome aliceSession = login("alice@novabank.local", "password");
        LoginOutcome adminSession = login("admin@novabank.local", "StrongBootstrapPass!2026");

        mockMvc.perform(patch("/api/users/admin/toggle-status/" + alice.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminSession.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("User Status Changed to: Disabled"));

        assertThat(refreshTokenRepository.countByUserIdAndRevokedAtIsNull(alice.getId())).isZero();
        assertThat(redisTemplate.hasKey("denylist:user:" + alice.getId())).isTrue();

        mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceSession.accessToken()))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));

        // Note: toggle-status already revoked the refresh token, so this hits the revoked-token (401) path
        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, aliceSession.rawRefreshToken())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void refreshWithActiveTokenForDisabledUserReturns403AndRevokesAllActiveTokens() throws Exception {
        User bob = userRepository.findByEmail("bob@novabank.local").orElseThrow();
        LoginOutcome firstSession = login("bob@novabank.local", "password");
        login("bob@novabank.local", "password");
        assertThat(refreshTokenRepository.countByUserIdAndRevokedAtIsNull(bob.getId())).isEqualTo(2L);

        // Disable user directly while active (unrevoked) refresh tokens still exist
        bob.setEnabled(false);
        userRepository.saveAndFlush(bob);

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie(RefreshCookieService.REFRESH_COOKIE_NAME, firstSession.rawRefreshToken())))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("User is disabled"));

        assertThat(refreshTokenRepository.countByUserIdAndRevokedAtIsNull(bob.getId())).isZero();
    }

    @Test
    void disabledUserLoginVerifiesPasswordFirstReturns403OnValidPasswordAnd401OnWrongPassword() throws Exception {
        User bob = userRepository.findByEmail("bob@novabank.local").orElseThrow();
        bob.setEnabled(false);
        userRepository.saveAndFlush(bob);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@novabank.local\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.statusCode").value(401));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@novabank.local\",\"password\":\"password\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.statusCode").value(403))
                .andExpect(jsonPath("$.message").value("User is disabled"));
    }

    private LoginOutcome login(String email, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statusCode").value(200))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn();

        String accessToken = JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
        String setCookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotBlank();
        return new LoginOutcome(accessToken, extractCookieValue(setCookie), setCookie);
    }

    private String extractCookieValue(String setCookieHeader) {
        String firstPart = setCookieHeader.split(";")[0];
        int eqIdx = firstPart.indexOf('=');
        return firstPart.substring(eqIdx + 1);
    }

    private String decodeSegment(String jwt, int index) {
        return new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[index]), StandardCharsets.UTF_8);
    }

    private void ensureUserEnabled(String email) {
        userRepository.findByEmail(email).ifPresent(user -> {
            if (!user.isEnabled()) {
                user.setEnabled(true);
                userRepository.saveAndFlush(user);
            }
        });
    }

    private record LoginOutcome(String accessToken, String rawRefreshToken, String setCookieHeader) {
    }
}