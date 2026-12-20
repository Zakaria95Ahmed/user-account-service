package com.example.useraccountservice.repository;

import com.example.useraccountservice.entity.Account;
import com.example.useraccountservice.entity.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AccountRepository extends JpaRepository<Account, Long> {

    @EntityGraph(attributePaths = "user")
    Optional<Account> findByAccountNumber(String accountNumber);

    boolean existsByAccountNumber(String accountNumber);

    @EntityGraph(attributePaths = "user")
    Optional<Account> findByUser(User user);

    @Override
    @EntityGraph(attributePaths = "user")
    Page<Account> findAll(Pageable pageable);
}