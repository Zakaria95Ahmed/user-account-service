package com.example.useraccountservice.controller;

import com.example.useraccountservice.dto.ApiResponse;
import com.example.useraccountservice.dto.AuthResponse;
import com.example.useraccountservice.dto.AuthSessionResult;
import com.example.useraccountservice.dto.LoginRequest;
import com.example.useraccountservice.dto.RegistrationRequest;
import com.example.useraccountservice.security.RefreshCookieService;
import com.example.useraccountservice.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final RefreshCookieService refreshCookieService;

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<AuthResponse>> register(@RequestBody @Valid RegistrationRequest registrationRequest) {
        ApiResponse<AuthResponse> response = authService.registerUser(registrationRequest);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthResponse>> login(@RequestBody @Valid LoginRequest loginRequest) {
        AuthSessionResult session = authService.loginUser(loginRequest);
        ResponseCookie refreshCookie = refreshCookieService.buildRefreshCookie(session.rawRefreshToken());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshCookie.toString())
                .body(session.response());
    }

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<AuthResponse>> refresh(HttpServletRequest request) {
        // Refresh token is read strictly from HttpOnly cookie (never from request body)
        String rawRefreshToken = refreshCookieService.extractRefreshToken(request);
        AuthSessionResult session = authService.refreshSession(rawRefreshToken);
        ResponseCookie rotatedCookie = refreshCookieService.buildRefreshCookie(session.rawRefreshToken());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, rotatedCookie.toString())
                .body(session.response());
    }

    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(
            HttpServletRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        String rawRefreshToken = refreshCookieService.extractRefreshToken(request);
        ApiResponse<Void> response = authService.logout(rawRefreshToken, authorizationHeader);
        ResponseCookie clearedCookie = refreshCookieService.buildClearCookie();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, clearedCookie.toString())
                .body(response);
    }

    @GetMapping("/hello")
    public ResponseEntity<ApiResponse<String>> hello() {
        return ResponseEntity.ok(new ApiResponse<>(HttpStatus.OK.value(), "Success", "Welcome To Nova Bank"));
    }
}