package com.example.useraccountservice.security;

import com.example.useraccountservice.exceptions.ServiceUnavailableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisLoginAttemptStore implements LoginAttemptStore {

    public static final int MAX_FAILED_ATTEMPTS = 5;
    public static final Duration LOCKOUT_DURATION = Duration.ofMinutes(15);

    private static final String ATTEMPTS_KEY_PREFIX = "auth:login:attempts:";
    private static final String LOCK_KEY_PREFIX = "auth:login:lock:";
    private static final String UNAVAILABLE_MESSAGE = "Authentication service temporarily unavailable";

    private final StringRedisTemplate redisTemplate;

    @Override
    public Optional<Long> getLockoutRemainingSeconds(String emailHash) {
        try {
            Long ttlSeconds = redisTemplate.getExpire(LOCK_KEY_PREFIX + emailHash, TimeUnit.SECONDS);
            if (ttlSeconds != null && ttlSeconds > 0) {
                return Optional.of(ttlSeconds);
            }
            return Optional.empty();
        } catch (RuntimeException ex) {
            log.error("Redis unavailable while checking login lockout (errorType={})", ex.getClass().getSimpleName());
            throw new ServiceUnavailableException(UNAVAILABLE_MESSAGE);
        }
    }

    @Override
    public Optional<Long> recordFailedAttempt(String emailHash) {
        try {
            String attemptsKey = ATTEMPTS_KEY_PREFIX + emailHash;
            Long count = redisTemplate.opsForValue().increment(attemptsKey);
            if (count != null && count == 1L) {
                redisTemplate.expire(attemptsKey, LOCKOUT_DURATION);
            }
            if (count != null && count >= MAX_FAILED_ATTEMPTS) {
                redisTemplate.opsForValue().set(LOCK_KEY_PREFIX + emailHash, "1", LOCKOUT_DURATION);
                redisTemplate.delete(attemptsKey);
                return Optional.of(LOCKOUT_DURATION.toSeconds());
            }
            return Optional.empty();
        } catch (RuntimeException ex) {
            log.error("Redis unavailable while recording failed login attempt (errorType={})", ex.getClass().getSimpleName());
            throw new ServiceUnavailableException(UNAVAILABLE_MESSAGE);
        }
    }

    @Override
    public void resetAttempts(String emailHash) {
        try {
            redisTemplate.delete(List.of(ATTEMPTS_KEY_PREFIX + emailHash, LOCK_KEY_PREFIX + emailHash));
        } catch (RuntimeException ex) {
            log.error("Redis unavailable while resetting login attempts (errorType={})", ex.getClass().getSimpleName());
            throw new ServiceUnavailableException(UNAVAILABLE_MESSAGE);
        }
    }
}