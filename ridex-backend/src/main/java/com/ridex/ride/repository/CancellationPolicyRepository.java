package com.ridex.ride.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.ride.entity.CancellationPolicy;
import com.ridex.ride.enums.CancelledBy;
import com.ridex.ride.enums.RideStatus;

public interface CancellationPolicyRepository extends JpaRepository<CancellationPolicy, String> {

    Optional<CancellationPolicy> findByCancelledByAndFromStatusAndActiveTrue(
            CancelledBy cancelledBy, RideStatus fromStatus);
}
