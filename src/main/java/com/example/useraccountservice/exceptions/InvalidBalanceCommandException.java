package com.example.useraccountservice.exceptions;

public class InvalidBalanceCommandException extends RuntimeException {

    public InvalidBalanceCommandException(String message) {
        super(message);
    }
}
