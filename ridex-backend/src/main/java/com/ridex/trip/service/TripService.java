package com.ridex.trip.service;

import java.time.Instant;
import java.util.Currency;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.ridex.rating.repository.RideRatingRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ridex.driver.repository.DriverProfileRepository;
import com.ridex.driver.entity.DriverProfile;
import com.ridex.notification.enums.DeliveryChannel;
import com.ridex.notification.service.Notifier;
import com.ridex.payment.service.PaymentService;
import com.ridex.points.service.PointsService;
import com.ridex.pricing.repository.PricingRuleRepository;
import com.ridex.pricing.model.Fare;
import com.ridex.pricing.service.FareCalculator;
import com.ridex.pricing.model.FareLine;
import com.ridex.pricing.dto.FareLineResponse;
import com.ridex.ride.repository.RideRequestRepository;
import com.ridex.ride.entity.RideRequest;
import com.ridex.ride.enums.RideStatus;
import com.ridex.shared.exception.ConflictException;
import com.ridex.shared.exception.NotFoundException;
import com.ridex.shared.util.OtpGenerator;
import com.ridex.trip.enums.ActorType;
import com.ridex.trip.entity.Trip;
import com.ridex.trip.entity.TripFareLine;
import com.ridex.trip.entity.TripStatusHistory;
import com.ridex.trip.dto.CompleteTripRequest;
import com.ridex.trip.dto.DriverTripSummary;
import com.ridex.trip.dto.FareComparisonResponse;
import com.ridex.trip.dto.StartTripRequest;
import com.ridex.trip.dto.TripResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.ridex.trip.repository.TripRepository;
import com.ridex.trip.repository.TripStatusHistoryRepository;

@Slf4j
@Service
@RequiredArgsConstructor
public class TripService {

    /**
     * How far past the quoted route the reported distance may go before it is capped.
     *
     * <p>The driver's app is the only thing that was there, so its number is used - but not
     * blindly. Without a bound, a wrong odometer or a tampered client prices the ride.
     */
    private static final double MAX_DISTANCE_OVERRUN = 2.0;

    /**
     * How far short of the quoted route the reported distance may fall before it is ignored.
     *
     * <p>A trip between the same two points cannot be a quarter of the route it was quoted on. A
     * number that low is a phone that never got a fix, not a shortcut - and pricing a real trip at
     * the base fare is as wrong as pricing it at double.
     */
    private static final double MIN_DISTANCE_SHORTFALL = 0.25;

    private final TripRepository tripRepository;
    private final TripStatusHistoryRepository tripStatusHistoryRepository;
    private final RideRequestRepository rideRequestRepository;
    private final DriverProfileRepository driverProfileRepository;
    private final PricingRuleRepository pricingRuleRepository;
    private final PasswordEncoder passwordEncoder;
    private final PickupCodeAttempts pickupCodeAttempts;
    private final PointsService pointsService;
    private final PaymentService paymentService;
    private final Notifier notifier;
    private final com.ridex.payment.repository.DriverEarningRepository driverEarningRepository;
    private final RideRatingRepository rideRatingRepository;

    /**
     * Creates the trip and its pickup code the moment a driver is assigned.
     *
     * @return the trip id, which is what the driver's app drives every later action against.
     */
    @Transactional
    public String createForAssignedRide(String rideId) {
        RideRequest ride = rideRequestRepository.findById(rideId)
                .orElseThrow(() -> new NotFoundException("No such ride."));

        DriverProfile driver = driverProfileRepository.findById(ride.getAssignedDriverId())
                .orElseThrow(() -> new NotFoundException("That ride has no driver."));

        String pickupCode = OtpGenerator.generate();

        Trip trip = new Trip();
        trip.setRideRequest(ride);
        trip.setDriver(driver);
        trip.setPickupCodeHash(passwordEncoder.encode(pickupCode));
        trip.setPickupCode(pickupCode);
        trip.setCurrency(ride.getCurrency());
        tripRepository.save(trip);

        record(trip, null, ride.getStatus(), ActorType.SYSTEM, null, "driver assigned");
        return trip.getId();
    }

    /** The driver is at the pickup point. The waiting clock starts here, on the server's word. */
    @Transactional
    public TripResponse arrive(String driverUserId, String tripId) {
        Trip trip = requireOwnTrip(driverUserId, tripId);
        RideRequest ride = trip.getRideRequest();

        RideStatus from = ride.getStatus();
        if (from == RideStatus.DRIVER_ASSIGNED) {
            ride.transitionTo(RideStatus.DRIVER_ARRIVING);
        }
        ride.transitionTo(RideStatus.DRIVER_AT_PICKUP);

        trip.setArrivedAt(Instant.now());
        rideRequestRepository.save(ride);
        tripRepository.save(trip);

        record(trip, from, ride.getStatus(), ActorType.DRIVER, trip.getDriver().getId(), null);
        return toResponse(trip);
    }

    /**
     * Starts the trip, once the pickup code checks out.
     *
     * <p>The same code whether it came from a scan or the keypad. The server decides whether it
     * matches - a client that decided would let a driver start a trip nobody boarded, which is a
     * fare.
     */
    @Transactional
    public TripResponse start(String driverUserId, String tripId, StartTripRequest request) {
        Trip trip = requireOwnTrip(driverUserId, tripId);
        RideRequest ride = trip.getRideRequest();

        if (trip.pickupCodeIsBurned()) {
            throw new ConflictException(
                    "Too many incorrect codes. Ask the rider to reopen their booking.");
        }

        if (!passwordEncoder.matches(request.pickupCode(), trip.getPickupCodeHash())) {
            // On its own transaction: this one is about to roll back, and an increment that rolls
            // back with it means the cap counts nothing.
            pickupCodeAttempts.recordFailure(tripId);
            throw new ConflictException("That pickup code is not correct.");
        }

        RideStatus from = ride.getStatus();
        ride.transitionTo(RideStatus.TRIP_STARTED);

        Instant now = Instant.now();
        trip.setWaitingSeconds(trip.waitedSecondsAt(now));
        trip.setStartedAt(now);

        rideRequestRepository.save(ride);
        tripRepository.save(trip);

        record(trip, from, ride.getStatus(), ActorType.DRIVER, trip.getDriver().getId(), null);
        return toResponse(trip);
    }

    /** Ends the trip and prices it from what actually happened, not from the quote. */
    @Transactional
    public TripResponse complete(String driverUserId, String tripId, CompleteTripRequest request) {
        Trip trip = requireOwnTrip(driverUserId, tripId);
        RideRequest ride = trip.getRideRequest();

        RideStatus from = ride.getStatus();
        ride.transitionTo(RideStatus.COMPLETED);

        int distance = boundedDistance(
                trip, request.distanceMeters(), ride.getFareEstimate().getDistanceMeters());

        var rule = pricingRuleRepository.findInForce(ride.getRideType().getId(), Instant.now())
                .orElseThrow(() -> new ConflictException("No pricing is in force for that ride type."));

        Fare fare = FareCalculator.calculate(
                rule.toRates(), distance, request.durationSeconds(), trip.getWaitingSeconds());

        trip.setActualDistanceMeters(distance);
        trip.setActualDurationSeconds(request.durationSeconds());
        trip.setCompletedAt(Instant.now());
        trip.setFinalFareMinor(fare.total().amountMinor());

        for (FareLine line : fare.lines()) {
            TripFareLine row = new TripFareLine();
            row.setLineType(line.type());
            row.setLabel(line.label());
            row.setAmountMinor(line.amount().amountMinor());
            row.setCurrency(line.amount().currency().getCurrencyCode());
            row.setSortOrder((short) line.sortOrder());
            trip.addFareLine(row);
        }

        rideRequestRepository.save(ride);
        tripRepository.save(trip);

        record(trip, from, ride.getStatus(), ActorType.DRIVER, trip.getDriver().getId(), null);

        // Charge, split and book the money. The discount the rider redeemed at booking is passed
        // through: the driver is still paid on the gross, and the platform funds the difference.
        // ponytail: cash only. A card gateway is another PaymentProvider, not a change here.
        // The method the rider chose at booking, not a constant: an online rider gets an order to
        // pay against, a cash rider has already handed the money over.
        paymentService.settleTrip(trip.getId(), ride.getDiscountMinor(), ride.getPaymentMethod());

        emailReceipt(trip, fare);

        // A driver referral is progress, not a payment: the referrer is paid only after the
        // referred driver has done a run of real trips inside the window.
        long referralPayout = pointsService.recordDriverTripForReferral(
                trip.getDriver().getUser().getId());
        if (referralPayout > 0) {
            paymentService.payDriverReferral(
                    pointsService.referrerOf(trip.getDriver().getUser().getId()),
                    referralPayout, trip.getCurrency());
        }

        // Points for the ride, and a pending referral settles here if this was the rider's first.
        // Awarding on completion rather than on signup means a referral pays for a rider, not for
        // an account somebody manufactured.
        pointsService.awardForCompletedRide(
                ride.getRider().getUser().getId(), ride.getId());

        return toResponse(trip);
    }

    /**
     * The receipt: quote against charge, line for line.
     *
     * <p>Only possible because the estimate was stored rather than overwritten - which is exactly
     * what a single fare_total column would have prevented.
     */
    @Transactional(readOnly = true)
    public FareComparisonResponse receipt(String rideId) {
        Trip trip = tripRepository.findByRideRequestId(rideId)
                .orElseThrow(() -> new NotFoundException("No trip for that ride."));

        if (trip.getFinalFareMinor() == null) {
            throw new ConflictException("That trip has not finished yet.");
        }

        var estimate = trip.getRideRequest().getFareEstimate();
        List<FareLineResponse> quoted = estimate.getLines().stream()
                .map(line -> new FareLineResponse(
                        line.getLineType(), line.getLabel(), line.getAmountMinor()))
                .toList();
        List<FareLineResponse> charged = trip.getFareLines().stream()
                .map(line -> new FareLineResponse(
                        line.getLineType(), line.getLabel(), line.getAmountMinor()))
                .toList();

        return new FareComparisonResponse(
                trip.getCurrency(),
                estimate.getTotalMinor(),
                trip.getFinalFareMinor(),
                trip.getFinalFareMinor() - estimate.getTotalMinor(),
                estimate.getDistanceMeters(),
                trip.getActualDistanceMeters() == null ? 0 : trip.getActualDistanceMeters(),
                quoted,
                charged);
    }

    /**
     * The reported distance, held to the quoted route in both directions.
     *
     * <p>The driver's app is the only thing that was there, so its number is used - but a
     * client-supplied distance is a client-supplied fare. Outside the band the quote is used
     * instead and the trip is logged for ops: one flagged trip is a bad fix, a driver with a
     * column of them is something else.
     */
    private int boundedDistance(Trip trip, int reported, int quoted) {
        int ceiling = (int) (quoted * MAX_DISTANCE_OVERRUN);
        int floor = (int) (quoted * MIN_DISTANCE_SHORTFALL);

        if (reported > ceiling || reported < floor) {
            int priced = reported > ceiling ? ceiling : quoted;
            log.warn("Trip {} reported {} m against a {} m quote; priced on {} m",
                    trip.getId(), reported, quoted, priced);
            return priced;
        }
        return reported;
    }

    private void record(Trip trip, RideStatus from, RideStatus to, ActorType actorType,
            String actorId, String reason) {
        TripStatusHistory history = new TripStatusHistory();
        history.setTripId(trip.getId());
        history.setFromStatus(from);
        history.setToStatus(to);
        history.setActorType(actorType);
        history.setActorId(actorId);
        history.setReason(reason);
        tripStatusHistoryRepository.save(history);
    }

    /**
     * Queues the receipt.
     *
     * <p>The lines are flattened into the outbox payload rather than looked up at send time: the
     * dispatcher may run hours later after a mail outage, and a receipt must say what was charged
     * then, not what the pricing rules say now.
     */
    private void emailReceipt(Trip trip, Fare fare) {
        String currency = fare.total().currency().getCurrencyCode();
        StringBuilder payload = new StringBuilder(money(fare.total().amountMinor(), currency))
                .append('\n');

        for (FareLine line : fare.lines()) {
            payload.append(line.label()).append('|')
                    .append(money(line.amount().amountMinor(), currency)).append('\n');
        }
        payload.append("Total|").append(money(fare.total().amountMinor(), currency));

        notifier.enqueue(DeliveryChannel.EMAIL,
                trip.getRideRequest().getRider().getUser().getEmail(),
                "RIDE_RECEIPT", payload.toString());
        notifier.notifyUser(trip.getRideRequest().getRider().getUser().getId(), "RIDE_RECEIPT",
                payload.toString(), "RIDE", trip.getRideRequest().getId());
    }

    /** Minor units to a display string. The currency is on the fare, never assumed. */
    private static String money(long amountMinor, String currency) {
        return "%s %s".formatted(currency,
                java.math.BigDecimal.valueOf(amountMinor, 2).toPlainString());
    }

    private Trip requireOwnTrip(String driverUserId, String tripId) {
        DriverProfile driver = driverProfileRepository.findByUserId(driverUserId)
                .orElseThrow(() -> new NotFoundException("No driver profile for this account."));
        return tripRepository.findByIdAndDriverId(tripId, driver.getId())
                .orElseThrow(() -> new NotFoundException("No such trip."));
    }

    /**
     * This driver's trips, newest first.
     *
     * <p>Earnings come from the driver_earnings row rather than the fare: what a driver made and
     * what the rider paid differ by the platform's commission, and showing the fare as income is a
     * support ticket every week.
     */
    @Transactional(readOnly = true)
    public List<DriverTripSummary> history(String driverUserId) {
        String driverId = driverProfileRepository.findByUserId(driverUserId)
                .orElseThrow(() -> new NotFoundException("No driver profile for this account."))
                .getId();

        return tripRepository.findTop50ByDriverIdOrderByCreatedAtDesc(driverId).stream()
                .map(this::toSummary)
                .toList();
    }

    private DriverTripSummary toSummary(Trip trip) {
        RideRequest ride = trip.getRideRequest();
        return new DriverTripSummary(
                trip.getId(),
                ride.getId(),
                ride.getStatus(),
                ride.getRider().getUser().displayName().orElse("Your rider"),
                ride.getPickupAddress(),
                ride.getDestinationAddress(),
                trip.getCurrency(),
                trip.getFinalFareMinor(),
                driverEarningRepository.findByTripId(trip.getId())
                        .map(earning -> earning.getNetAmountMinor())
                        .orElse(null),
                trip.getActualDistanceMeters(),
                trip.getCompletedAt(),
                rideRatingRepository.findByRideId(ride.getId())
                        .map(rating -> rating.getStars())
                        .orElse(null));
    }

    // Package-visible: the live location feed follows a trip for exactly these states.
    static final Set<RideStatus> IN_PROGRESS = EnumSet.of(
            RideStatus.DRIVER_ASSIGNED, RideStatus.DRIVER_ARRIVING,
            RideStatus.DRIVER_AT_PICKUP, RideStatus.TRIP_STARTED);

    /**
     * Whether this user may follow the trip's live location: its rider or its driver, and only
     * while it is under way. A finished trip's route is history, not something to keep watching.
     */
    @Transactional(readOnly = true)
    public boolean canWatch(String userId, String tripId) {
        return tripRepository.findById(tripId)
                .filter(trip -> IN_PROGRESS.contains(trip.getRideRequest().getStatus()))
                .map(trip -> userId.equals(trip.getRideRequest().getRider().getUser().getId())
                        || userId.equals(trip.getDriver().getUser().getId()))
                .orElse(false);
    }

    /** The driver's unfinished trip, if any: an app killed mid-trip must reopen on it. */
    @Transactional(readOnly = true)
    public Optional<TripResponse> currentForDriver(String driverUserId) {
        DriverProfile driver = driverProfileRepository.findByUserId(driverUserId)
                .orElseThrow(() -> new NotFoundException("No driver profile for this account."));
        return tripRepository.findFirstByDriverIdAndRideRequestStatusInOrderByCreatedAtDesc(driver.getId(), IN_PROGRESS)
                .map(this::toResponse);
    }

    /** The trip a driver is on, for the screens between accepting an offer and completing it. */
    @Transactional(readOnly = true)
    public TripResponse forDriver(String driverUserId, String tripId) {
        return toResponse(requireOwnTrip(driverUserId, tripId));
    }

    private TripResponse toResponse(Trip trip) {
        RideRequest ride = trip.getRideRequest();
        return new TripResponse(
                trip.getId(),
                ride.getId(),
                ride.getStatus(),
                // An email address is a worse greeting than none at all.
                ride.getRider().getUser().displayName().orElse("Your rider"),
                ride.getRider().getUser().getPhone(),
                ride.getPickupAddress(),
                ride.getDestinationAddress(),
                ride.getPickupLat().doubleValue(),
                ride.getPickupLng().doubleValue(),
                ride.getDestinationLat().doubleValue(),
                ride.getDestinationLng().doubleValue(),
                trip.getArrivedAt(),
                trip.getStartedAt(),
                trip.getCompletedAt(),
                trip.getWaitingSeconds(),
                trip.getCurrency(),
                ride.getQuotedFareMinor(),
                ride.getPaymentMethod().name(),
                trip.getActualDistanceMeters(),
                rideRatingRepository.findByRideId(ride.getId())
                        .map(rating -> rating.getStars())
                        .orElse(null),
                trip.getFinalFareMinor());
    }


    Currency currencyOf(Trip trip) {
        return Currency.getInstance(trip.getCurrency());
    }
}
