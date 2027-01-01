package com.ridex.points.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.points.entity.Referral;
import com.ridex.points.enums.ReferralStatus;

public interface ReferralRepository extends JpaRepository<Referral, String> {

    Optional<Referral> findByRefereeUserId(String refereeUserId);

    List<Referral> findByReferrerUserIdOrderByCreatedAtDesc(String referrerUserId);

    long countByReferrerUserIdAndStatus(String referrerUserId, ReferralStatus status);
}
