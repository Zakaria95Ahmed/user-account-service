package com.example.useraccountservice.repository;

import com.example.useraccountservice.entity.LedgerEntry;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.List;

/**
 * Append-only ledger repository (KI-126): intentionally extends plain Repository rather than JpaRepository
 * so no update or delete methods exist on the application repository surface.
 */
public interface LedgerEntryRepository extends Repository<LedgerEntry, Long> {

    LedgerEntry save(LedgerEntry entity);

    List<LedgerEntry> findByAccountNumberOrderByIdAsc(String accountNumber);

    List<LedgerEntry> findByCommandIdOrderByIdAsc(String commandId);

    long count();

    long countByCommandId(String commandId);

    @Query(value = """
            SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END), 0.0000)
            FROM ledger_entries
            WHERE account_number = :accountNumber
            """, nativeQuery = true)
    BigDecimal sumSignedBalanceByAccountNumber(@Param("accountNumber") String accountNumber);
}
