package com.ridex.pricing.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.pricing.entity.FareEstimate;

public interface FareEstimateRepository extends JpaRepository<FareEstimate, String> {
}
