package com.example.useraccountservice;

import com.example.useraccountservice.security.AuthenticatedUser;
import com.example.useraccountservice.security.JwtKeyProvider;
import com.example.useraccountservice.security.JwtService;
import com.jayway.jsonpath.JsonPath;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtRs256AndJwksTests {

    private static final String ISSUER = "novabank-user-account-service";

    @Test
    void missingKeysInProductionModeFailsStartupClearly() {
        assertThatThrownBy(() -> new JwtKeyProvider("", "", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_PRIVATE_KEY_B64")
                .hasMessageContaining("JWT_PUBLIC_KEY_B64");

        assertThatThrownBy(() -> new JwtKeyProvider("not-empty", "", false))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void explicitBase64KeyPairGeneratesRs256TokenWithKidThumbprintAndPublicOnlyJwks() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        String privB64 = Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
        String pubB64 = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());

        JwtKeyProvider keyProvider = new JwtKeyProvider(privB64, pubB64, false);
        JwtService jwtService = new JwtService(keyProvider, ISSUER, 900_000L);

        String token = jwtService.generateAccessToken(42L, "alice@novabank.local", List.of("CUSTOMER", "ADMIN"));
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);

        String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);

        assertThat((String) JsonPath.read(headerJson, "$.alg")).isEqualTo("RS256");
        assertThat((String) JsonPath.read(headerJson, "$.typ")).isEqualTo("JWT");
        assertThat((String) JsonPath.read(headerJson, "$.kid")).isEqualTo(keyProvider.getKid());
        assertThat(keyProvider.getKid()).hasSize(43);

        assertThat((String) JsonPath.read(payloadJson, "$.sub")).isEqualTo("alice@novabank.local");
        assertThat(((Number) JsonPath.read(payloadJson, "$.userId")).longValue()).isEqualTo(42L);
        assertThat((List<String>) JsonPath.read(payloadJson, "$.roles")).containsExactly("CUSTOMER", "ADMIN");
        assertThat((String) JsonPath.read(payloadJson, "$.iss")).isEqualTo(ISSUER);
        assertThat((String) JsonPath.read(payloadJson, "$.jti")).isNotBlank();
        assertThat((Number) JsonPath.read(payloadJson, "$.iat")).isNotNull();
        assertThat((Number) JsonPath.read(payloadJson, "$.exp")).isNotNull();

        AuthenticatedUser verified = jwtService.parseAndVerifyAccessToken(token);
        assertThat(verified.userId()).isEqualTo(42L);
        assertThat(verified.email()).isEqualTo("alice@novabank.local");
        assertThat(verified.roles()).containsExactly("CUSTOMER", "ADMIN");
        assertThat(verified.jti()).isEqualTo(JsonPath.read(payloadJson, "$.jti"));

        Map<String, Object> jwks = keyProvider.getJwksDocument();
        List<?> keys = (List<?>) jwks.get("keys");
        assertThat(keys).hasSize(1);
        Map<String, Object> jwk = (Map<String, Object>) keys.get(0);
        assertThat(jwk.keySet()).containsExactlyInAnyOrder("kty", "use", "alg", "kid", "n", "e");
        assertThat(jwk).doesNotContainKeys("d", "p", "q", "dp", "dq", "qi", "oth");
        assertThat(jwk.get("kty")).isEqualTo("RSA");
        assertThat(jwk.get("alg")).isEqualTo("RS256");
        assertThat(jwk.get("kid")).isEqualTo(keyProvider.getKid());
    }

    @Test
    void rejectsAlgNoneHs256WithPublicKeyExpiredAndTamperedTokens() throws Exception {
        JwtKeyProvider keyProvider = new JwtKeyProvider("", "", true);
        JwtService jwtService = new JwtService(keyProvider, ISSUER, 900_000L);

        long nowSec = Instant.now().getEpochSecond();
        String payloadJson = """
                {"sub":"alice@novabank.local","userId":1,"roles":["ADMIN"],"iss":"%s","jti":"%s","iat":%d,"exp":%d}
                """.formatted(ISSUER, UUID.randomUUID(), nowSec, nowSec + 600);
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));

        String noneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String algNoneToken = noneHeader + "." + encodedPayload + ".";
        assertThatThrownBy(() -> jwtService.parseAndVerifyAccessToken(algNoneToken))
                .isInstanceOf(JwtException.class);

        String hs256Header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String signingInput = hs256Header + "." + encodedPayload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(keyProvider.getPublicKey().getEncoded(), "HmacSHA256"));
        String hs256Sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
        String hs256Token = signingInput + "." + hs256Sig;
        assertThatThrownBy(() -> jwtService.parseAndVerifyAccessToken(hs256Token))
                .isInstanceOf(JwtException.class);

        String expiredToken = Jwts.builder()
                .header().keyId(keyProvider.getKid()).and()
                .id(UUID.randomUUID().toString())
                .issuer(ISSUER)
                .subject("alice@novabank.local")
                .claim("userId", 1L)
                .claim("roles", List.of("CUSTOMER"))
                .issuedAt(Date.from(Instant.now().minusSeconds(120)))
                .expiration(Date.from(Instant.now().minusSeconds(60)))
                .signWith(keyProvider.getPrivateKey(), Jwts.SIG.RS256)
                .compact();
        assertThatThrownBy(() -> jwtService.parseAndVerifyAccessToken(expiredToken))
                .isInstanceOf(JwtException.class);

        String validToken = jwtService.generateAccessToken(1L, "alice@novabank.local", List.of("CUSTOMER"));
        String[] segments = validToken.split("\\.");
        String tamperedToken = segments[0] + "." + encodedPayload + "." + segments[2];
        assertThatThrownBy(() -> jwtService.parseAndVerifyAccessToken(tamperedToken))
                .isInstanceOf(JwtException.class);
    }
}