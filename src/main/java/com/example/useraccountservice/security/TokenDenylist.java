package com.example.useraccountservice.security;

import java.time.Duration;

public interface TokenDenylist {

    void denyJti(String jti, Duration ttl);

    boolean isJtiDenied(String jti);

    void denyUser(Long userId, Duration ttl);

    void clearUserDenial(Long userId);

    boolean isUserDenied(Long userId);
}