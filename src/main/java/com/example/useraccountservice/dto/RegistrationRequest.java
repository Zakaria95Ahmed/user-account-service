package com.example.useraccountservice.dto;

import com.example.useraccountservice.validation.MaxUtf8Bytes;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistrationRequest {

    @NotBlank(message = "Email is required")
    @Email(message = "Email must be a valid email address")
    @Size(max = 255, message = "Email must be at most 255 characters")
    private String email;

    @NotBlank(message = "Password is required")
    @Size(min = 8, message = "Password must be at least 8 characters")
    @MaxUtf8Bytes(value = 72, message = "Password must be at most 72 bytes (UTF-8)")
    private String password;

    @NotBlank(message = "Firstname is required")
    @Size(max = 100, message = "Firstname must be at most 100 characters")
    private String firstName;

    @Size(max = 100, message = "Lastname must be at most 100 characters")
    private String lastName;

    /**
     * @deprecated Ignored by the server; self-registration always assigns CUSTOMER.
     * Kept only so legacy clients sending this field do not break deserialization.
     */
    @Deprecated
    private String role;
}