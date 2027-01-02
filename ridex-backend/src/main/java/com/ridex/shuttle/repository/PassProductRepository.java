package com.ridex.shuttle.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.shuttle.entity.PassProduct;

public interface PassProductRepository extends JpaRepository<PassProduct, String> {

    List<PassProduct> findByRouteIdAndActiveTrueOrderByPriceMinorAsc(String routeId);

    List<PassProduct> findByRouteId(String routeId);
}
