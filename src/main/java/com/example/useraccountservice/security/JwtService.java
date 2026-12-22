package com.example.useraccountservice.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class JwtService {

    private static final String REQUIRED_ALGORITHM = "RS256";

    private final JwtKeyProvider keyProvider;
    private final String issuer;
    private final long expirationMs;

    public JwtService(
            JwtKeyProvider keyProvider,
            @Value("${jwt.issuer}") String issuer,
            @Value("${jwt.expiration}") long expirationMs
    ) {
        if (issuer == null || issuer.isBlank()) {
            throw new IllegalStateException("jwt.issuer must be non-blank");
        }
        if (expirationMs <= 0) {
            throw new IllegalStateException("jwt.expiration must be positive");
        }
        this.keyProvider = keyProvider;
        this.issuer = issuer;
        this.expirationMs = expirationMs;
    }

    public String generateAccessToken(Long userId, String email, List<String> roles) {
        Instant now = Instant.now();
        Instant expiresAt = now.plusMillis(expirationMs);
        String jti = UUID.randomUUID().toString();

        return Jwts.builder()
                .header()
                    .type("JWT")
                    .keyId(keyProvider.getKid())
                .and()
                .id(jti)
                .issuer(issuer)
                .subject(email)
                .claim("userId", userId)
                .claim("roles", roles)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(keyProvider.getPrivateKey(), Jwts.SIG.RS256)
                .compact();
    }

    public AuthenticatedUser parseAndVerifyAccessToken(String token) {
        if (token == null || token.isBlank()) {
            throw new JwtException("Token is blank");
        }

        // Verify locally with RSA public key (rejects alg=none, HS256-with-public-key, expired, tampered, wrong issuer)
        Jws<Claims> jws = Jwts.parser()
                .verifyWith(keyProvider.getPublicKey())
                .requireIssuer(issuer)
                .build()
                .parseSignedClaims(token);

        String alg = jws.getHeader().getAlgorithm();
        if (!REQUIRED_ALGORITHM.equals(alg)) {
            throw new JwtException("Unsupported JWT algorithm");
        }

        Claims claims = jws.getPayload();
        String subject = claims.getSubject();
        String jti = claims.getId();
        Number userIdNumber = claims.get("userId", Number.class);
        Date expiration = claims.getExpiration();

        if (subject == null || subject.isBlank()
                || jti == null || jti.isBlank()
                || userIdNumber == null
                || expiration == null) {
            throw new JwtException("Missing required JWT claims");
        }

        List<?> rawRoles = claims.get("roles", List.class);
        List<String> roles = rawRoles == null
                ? List.of()
                : rawRoles.stream()
                        .filter(Objects::nonNull)
                        .map(Object::toString)
                        .filter(r -> !r.isBlank())
                        .toList();

        return new AuthenticatedUser(
                userIdNumber.longValue(),
                subject,
                roles,
                jti,
                expiration.toInstant()
        );
    }

    public Duration getAccessTokenTtl() {
        return Duration.ofMillis(expirationMs);
    }

    public String getIssuer() {
        return issuer;
    }

    public String getKid() {
        return keyProvider.getKid();
    }
}