package com.ridex.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.ridex.IntegrationTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import com.ridex.auth.repository.UserRepository;
import com.ridex.auth.entity.User;
import com.ridex.auth.enums.UserRole;
import com.ridex.auth.enums.UserStatus;
import com.ridex.dispatch.enums.OfferStatus;
import com.ridex.driver.repository.DriverProfileRepository;
import com.ridex.driver.service.DriverProfileService;
import com.ridex.driver.enums.DriverOnboardingStatus;
import com.ridex.driver.entity.DriverProfile;
import com.ridex.location.service.DriverPresence;
import com.ridex.maps.service.MapsService;
import com.ridex.maps.model.RouteEstimate;
import com.ridex.pricing.service.FareEstimateService;
import com.ridex.pricing.dto.EstimateRequest;
import com.ridex.ride.repository.RideRequestRepository;
import com.ridex.ride.service.RideRequestService;
import com.ridex.ride.enums.RideStatus;
import com.ridex.ride.dto.CreateRideRequest;
import com.ridex.rider.service.RiderProfileService;
import com.ridex.dispatch.scheduler.DispatchSweep;
import com.ridex.dispatch.service.OfferNotifier;
import com.ridex.dispatch.repository.RideOfferRepository;

@IntegrationTest
class DispatchSweepTest {

    private static final EstimateRequest ROUTE = new EstimateRequest(12.9352, 77.6245, 12.9784, 77.6408);
    // A second pickup, so a stub can fail one ride's search and not the other's.
    private static final EstimateRequest OTHER_ROUTE = new EstimateRequest(12.9411, 77.6302, 12.9784, 77.6408);

    @MockitoBean private MapsService mapsProvider;
    @MockitoBean private DriverPresence driverPresence;
    @MockitoBean private OfferNotifier offerNotifier;

    @Autowired private DispatchSweep dispatchSweep;
    @Autowired private RideRequestService rideRequestService;
    @Autowired private RideRequestRepository rideRequestRepository;
    @Autowired private RideOfferRepository rideOfferRepository;
    @Autowired private FareEstimateService fareEstimateService;
    @Autowired private DriverProfileRepository driverProfileRepository;
    @Autowired private DriverProfileService driverProfileService;
    @Autowired private RiderProfileService riderProfileService;
    @Autowired private UserRepository userRepository;
    // The test class is not @Transactional on purpose, so a modifying query needs its own.
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactions;
    @Autowired private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    // A setField on the shared singleton outlives this test and leaks into every
// other test class that reuses the cached Spring context.
    @AfterEach
    void restoreSearchTimeout() {
        ReflectionTestUtils.setField(dispatchSweep, "searchTimeoutSeconds", 180L);
    }

    private String riderUserId;

    @BeforeEach
    void setUp() {
        when(mapsProvider.route(anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenReturn(new RouteEstimate(8200, 1080, "8.2 km", "18 mins", null));
        riderUserId = newRider();
    }

    @Test
    void aRideNobodyAcceptsIsWidenedRatherThanLeftSearching() {
        when(driverPresence.nearby(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of(newApprovedOnDutyDriverProfileId()));

        String rideId = book();
        expireEveryOfferFor(rideId);

        dispatchSweep.sweep();

        // Second wave, wider radius. Recorded on the ride, not inferred from offers: the only
        // nearby driver was already asked, so this wave writes no new offer and an inferred wave
        // would sit on 1 forever.
        var ride = rideRequestRepository.findById(rideId).orElseThrow();
        assertThat(ride.getSearchWave()).isEqualTo((short) 2);
        assertThat(ride.getStatus()).isEqualTo(RideStatus.SEARCHING);
    }

    @Test
    void aRideWithNobodyToOfferItToEventuallyExpires() {
        // Nobody on duty anywhere: the search cannot succeed and must not run forever.
        when(driverPresence.nearby(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of());

        String rideId = book();
        ReflectionTestUtils.setField(dispatchSweep, "searchTimeoutSeconds", 0L);

        dispatchSweep.sweep();

        assertThat(rideRequestRepository.findById(rideId).orElseThrow().getStatus())
                .isEqualTo(RideStatus.EXPIRED);
        // The rider is told, rather than left watching a spinner.
        verify(offerNotifier).searchGaveUp(rideId);
    }

    @Test
    void aRideWithALiveOfferIsLeftAlone() {
        when(driverPresence.nearby(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of(newApprovedOnDutyDriverProfileId()));

        String rideId = book();
        short waveBefore = rideRequestRepository.findById(rideId).orElseThrow().getSearchWave();

        dispatchSweep.sweep();

        // Somebody is still counting down; widening now would wake a second driver for nothing.
        assertThat(rideRequestRepository.findById(rideId).orElseThrow().getSearchWave())
                .isEqualTo(waveBefore);
    }

    @Test
    void oneRideThatFailsDoesNotHoldUpTheRest() {
        when(driverPresence.nearby(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of());
        String poisoned = book(OTHER_ROUTE);
        String healthy = book(ROUTE);
        when(driverPresence.nearby(eq(OTHER_ROUTE.pickupLat()), anyDouble(), anyDouble(), anyInt()))
                .thenThrow(new IllegalStateException("presence is down"));

        double failuresBefore = meterRegistry.get("ridex.dispatch.sweep.failures").counter().count();
        long sweepsBefore = meterRegistry.get("ridex.dispatch.sweep").timer().count();

        dispatchSweep.sweep();

        // Timed once, and the failure counted where an alert can see it.
        assertThat(meterRegistry.get("ridex.dispatch.sweep").timer().count()).isEqualTo(sweepsBefore + 1);
        assertThat(meterRegistry.get("ridex.dispatch.sweep.failures").counter().count())
                .isGreaterThanOrEqualTo(failuresBefore + 1);

        // The failing ride rolled back alone; the other still widened in the same sweep.
        assertThat(rideRequestRepository.findById(poisoned).orElseThrow().getSearchWave())
                .isEqualTo((short) 1);
        assertThat(rideRequestRepository.findById(healthy).orElseThrow().getSearchWave())
                .isEqualTo((short) 2);
    }

    /**
     * Ages the offers out by asking the sweep query to look from the future, rather than
     * backdating expires_at - which ck_ride_offers_window correctly refuses, since an offer that
     * expired before it was made is not a thing.
     */
    private void expireEveryOfferFor(String rideId) {
        Instant afterEverything = rideOfferRepository.findAll().stream()
                .filter(offer -> offer.getRideRequest().getId().equals(rideId))
                .map(offer -> offer.getExpiresAt())
                .max(Instant::compareTo)
                .orElseThrow()
                .plusSeconds(1);

        transactions.executeWithoutResult(status ->
                rideOfferRepository.expireOverdue(
                        rideId, afterEverything, OfferStatus.OFFERED, OfferStatus.EXPIRED));
    }

    private String book() {
        return book(ROUTE);
    }

    private String book(EstimateRequest route) {
        return rideRequestService.create(riderUserId, new CreateRideRequest(
                fareEstimateService.estimate(riderUserId, route).get(0).estimateId(), null, null, null, null)).id();
    }

    private String newRider() {
        User user = newUser(UserRole.RIDER);
        riderProfileService.createFor(user);
        return user.getId();
    }

    private String newApprovedOnDutyDriverProfileId() {
        User user = newUser(UserRole.DRIVER);
        DriverProfile profile = driverProfileService.createFor(user);
        profile.setOnboardingStatus(DriverOnboardingStatus.APPROVED);
        profile.setOnDuty(true);
        return driverProfileRepository.save(profile).getId();
    }

    private User newUser(UserRole role) {
        User user = new User();
        user.setEmail("sweep-" + System.nanoTime() + "@example.com");
        user.setPasswordHash("irrelevant");
        user.setStatus(UserStatus.ACTIVE);
        user.setRoles(EnumSet.of(role));
        return userRepository.save(user);
    }
}
