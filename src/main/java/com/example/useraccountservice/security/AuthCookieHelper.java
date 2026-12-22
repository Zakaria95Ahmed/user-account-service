package com.example.useraccountservice.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class AuthCookieHelper {

    public static final String REFRESH_COOKIE_NAME = "refresh_token";
    public static final String REFRESH_COOKIE_PATH = "/api/auth";

    private final String sameSite;
    private final boolean secure;
    private final Duration refreshTtl;

    public AuthCookieHelper(
            @Value("${app.auth.cookie.same-site:Lax}") String sameSite,
            @Value("${app.auth.cookie.secure:true}") boolean secure,
            @Value("${jwt.refresh-expiration-seconds:604800}") long refreshExpirationSeconds
    ) {
        this.sameSite = sameSite;
        this.secure = secure;
        this.refreshTtl = Duration.ofSeconds(refreshExpirationSeconds);
    }

    public ResponseCookie createRefreshCookie(String rawRefreshToken) {
        return ResponseCookie.from(REFRESH_COOKIE_NAME, rawRefreshToken)
                .httpOnly(true)
                .secure(secure)
                .path(REFRESH_COOKIE_PATH)
                .sameSite(sameSite)
                .maxAge(refreshTtl)
                .build();
    }

    public ResponseCookie clearRefreshCookie() {
        return ResponseCookie.from(REFRESH_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(secure)
                .path(REFRESH_COOKIE_PATH)
                .sameSite(sameSite)
                .maxAge(Duration.ZERO)
                .build();
    }
}