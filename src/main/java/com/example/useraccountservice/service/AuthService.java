package com.example.useraccountservice.service;

import com.example.useraccountservice.dto.ApiResponse;
import com.example.useraccountservice.dto.AuthResponse;
import com.example.useraccountservice.dto.AuthSessionResult;
import com.example.useraccountservice.dto.LoginRequest;
import com.example.useraccountservice.dto.RegistrationRequest;

public interface AuthService {

    ApiResponse<AuthResponse> registerUser(RegistrationRequest registrationRequest);

    AuthSessionResult loginUser(LoginRequest loginRequest);

    AuthSessionResult refreshSession(String rawRefreshToken);

    ApiResponse<Void> logout(String rawRefreshToken, String authorizationHeader);
}