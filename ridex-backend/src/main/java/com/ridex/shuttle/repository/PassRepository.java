package com.ridex.shuttle.repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.ridex.shuttle.entity.Pass;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface PassRepository extends JpaRepository<Pass, String> {

    List<Pass> findByRiderIdOrderByEndsOnDesc(String riderId);

    // The lookup on every shuttle booking: does this rider hold a live pass for this route?
    @Query("SELECT p FROM Pass p WHERE p.rider.id = :riderId AND p.routeId = :routeId "
            + "AND p.status = 'ACTIVE' AND p.startsOn <= :on AND p.endsOn >= :on "
            + "ORDER BY p.endsOn ASC")
    List<Pass> findLive(@Param("riderId") String riderId, @Param("routeId") String routeId,
            @Param("on") LocalDate on);

    Optional<Pass> findByIdAndRiderId(String id, String riderId);

    /** Every pass sold, newest first - the admin list. Unpaid attempts included, marked as such. */
    Page<Pass> findAllByOrderByCreatedAtDesc(Pageable page);

    /** Passes running on a route today - what its pass limit is counted against. */
    @Query("SELECT COUNT(p) FROM Pass p WHERE p.routeId = :routeId AND p.status = 'ACTIVE' AND p.endsOn >= :today")
    long countRunningOnRoute(@Param("routeId") String routeId, @Param("today") LocalDate today);

    /** Passes of one product still running - what repricing or withdrawing it would affect. */
    @Query(
            "SELECT COUNT(p) FROM Pass p WHERE p.product.id = :productId AND p.status = 'ACTIVE' AND p.endsOn >= :today")
    long countRunning(@Param("productId") String productId, @Param("today") LocalDate today);
}
