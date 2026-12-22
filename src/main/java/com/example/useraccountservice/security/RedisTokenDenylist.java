package com.example.useraccountservice.security;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisTokenDenylist implements TokenDenylist {

    private static final String JTI_PREFIX = "denylist:jti:";
    private static final String USER_PREFIX = "denylist:user:";

    private final StringRedisTemplate redisTemplate;

    @Override
    public void denyJti(String jti, Duration ttl) {
        if (jti == null || jti.isBlank() || ttl == null || ttl.isZero() || ttl.isNegative()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(JTI_PREFIX + jti, "1", ttl);
        } catch (RuntimeException ex) {
            log.warn("Redis unavailable while writing JTI denylist entry (errorType={})", ex.getClass().getSimpleName());
        }
    }

    @Override
    public boolean isJtiDenied(String jti) {
        if (jti == null || jti.isBlank()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(JTI_PREFIX + jti));
        } catch (RuntimeException ex) {
            // Fail-open on denylist reads without logging sensitive data
            log.warn("Redis unavailable during JTI denylist check; failing open (errorType={})", ex.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public void denyUser(Long userId, Duration ttl) {
        if (userId == null || ttl == null || ttl.isZero() || ttl.isNegative()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(USER_PREFIX + userId, "1", ttl);
        } catch (RuntimeException ex) {
            log.warn("Redis unavailable while writing user denylist entry (errorType={})", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void clearUserDenial(Long userId) {
        if (userId == null) {
            return;
        }
        try {
            redisTemplate.delete(USER_PREFIX + userId);
        } catch (RuntimeException ex) {
            log.warn("Redis unavailable while clearing user denylist entry (errorType={})", ex.getClass().getSimpleName());
        }
    }

    @Override
    public boolean isUserDenied(Long userId) {
        if (userId == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(USER_PREFIX + userId));
        } catch (RuntimeException ex) {
            // Fail-open on denylist reads without logging sensitive data
            log.warn("Redis unavailable during user denylist check; failing open (errorType={})", ex.getClass().getSimpleName());
            return false;
        }
    }
}