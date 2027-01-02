package com.ridex.payment.repository;

import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.payment.entity.DriverPayout;
import com.ridex.payment.enums.PayoutStatus;
public interface DriverPayoutRepository extends JpaRepository<DriverPayout, String> {

    List<DriverPayout> findByDriverIdOrderByCreatedAtDesc(String driverId);

    Page<DriverPayout> findAllByOrderByCreatedAtDesc(Pageable pageable);

    Page<DriverPayout> findByStatusOrderByCreatedAtDesc(PayoutStatus status, Pageable pageable);

    long countByStatus(PayoutStatus status);
}
