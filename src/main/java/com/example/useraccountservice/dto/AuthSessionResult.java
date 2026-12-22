package com.example.useraccountservice.dto;

public record AuthSessionResult(
        ApiResponse<AuthResponse> response,
        String rawRefreshToken
) {
}