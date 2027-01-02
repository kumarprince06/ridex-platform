package com.ridex.pricing.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.pricing.entity.RideType;

public interface RideTypeRepository extends JpaRepository<RideType, String> {

    List<RideType> findByActiveTrueOrderBySortOrderAsc();
}
