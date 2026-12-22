package com.example.useraccountservice.security;

import java.security.Principal;
import java.time.Instant;
import java.util.List;

public record AuthenticatedUser(
        Long userId,
        String email,
        List<String> roles,
        String jti,
        Instant expiresAt
) implements Principal {

    @Override
    public String getName() {
        return email;
    }
}