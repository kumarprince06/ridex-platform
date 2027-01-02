package com.ridex.wallet.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import com.ridex.wallet.entity.DriverWalletTopUp;

public interface DriverWalletTopUpRepository extends JpaRepository<DriverWalletTopUp, String> {

    Optional<DriverWalletTopUp> findByIdAndDriverId(String id, String driverId);

    Optional<DriverWalletTopUp> findByDriverIdAndIdempotencyKey(String driverId, String idempotencyKey);

    /** An unpaid checkout for the same amount is reopened, not duplicated. */
    Optional<DriverWalletTopUp> findFirstByDriverIdAndStatusAndAmountMinorOrderByCreatedAtDesc(
            String driverId, String status, long amountMinor);

    Optional<DriverWalletTopUp> findByProviderOrderId(String providerOrderId);

    boolean existsByProviderPaymentId(String providerPaymentId);
}
