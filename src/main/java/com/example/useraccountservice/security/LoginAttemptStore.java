package com.example.useraccountservice.security;

import java.util.Optional;

public interface LoginAttemptStore {

    /**
     * Returns remaining lockout seconds if the email hash is currently locked out.
     * Fails closed (throws ServiceUnavailableException) when backing store is unreachable.
     */
    Optional<Long> getLockoutRemainingSeconds(String emailHash);

    /**
     * Records a failed login attempt for the email hash.
     * Returns lockout duration in seconds if this failure triggered the lockout threshold; empty otherwise.
     * Fails closed (throws ServiceUnavailableException) when backing store is unreachable.
     */
    Optional<Long> recordFailedAttempt(String emailHash);

    /**
     * Resets failed attempt counter and any lockout state after a successful authentication.
     * Fails closed (throws ServiceUnavailableException) when backing store is unreachable.
     */
    void resetAttempts(String emailHash);
}