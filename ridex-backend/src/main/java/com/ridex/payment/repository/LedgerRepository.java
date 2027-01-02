package com.ridex.payment.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.ridex.payment.enums.LedgerAccountType;
import com.ridex.payment.entity.LedgerEntry;
import java.time.Instant;

public interface LedgerRepository extends JpaRepository<LedgerEntry, String> {

    // Credits minus debits. The balance is derived every time, never stored.
    @Query("SELECT COALESCE(SUM(CASE WHEN e.direction = 'CREDIT' THEN e.amountMinor "
            + "ELSE -e.amountMinor END), 0) FROM LedgerEntry e "
            + "WHERE e.accountType = :type AND e.accountId = :accountId")
    long balanceOf(@Param("type") LedgerAccountType type, @Param("accountId") String accountId);

    boolean existsByIdempotencyKey(String idempotencyKey);

    /** One entry type's credits since a moment - the dashboard's commission today. */
    @Query("SELECT COALESCE(SUM(e.amountMinor), 0) FROM LedgerEntry e WHERE e.accountType = :type "
            + "AND e.entryType = :entryType AND e.direction = 'CREDIT' AND e.createdAt >= :since")
    long creditsSince(@Param("type") LedgerAccountType type, @Param("entryType") String entryType,
            @Param("since") Instant since);
}
