package com.ridex.shuttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ridex.IntegrationTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.ridex.payment.service.PaymentProviders;

import com.ridex.auth.repository.UserRepository;
import com.ridex.auth.entity.User;
import com.ridex.auth.enums.UserRole;
import com.ridex.auth.enums.UserStatus;
import com.ridex.rider.service.RiderProfileService;
import com.ridex.shared.exception.ConflictException;
import com.ridex.shared.exception.ValidationException;
import com.ridex.shuttle.entity.*;
import com.ridex.shuttle.enums.*;
import com.ridex.payment.enums.PaymentMethod;
import com.ridex.shuttle.dto.BookSeatRequest;
import com.ridex.payment.repository.PaymentRepository;
import com.ridex.payment.service.PaymentWebhookService;
import com.ridex.points.service.PointsService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import com.ridex.shuttle.repository.PassProductRepository;
import com.ridex.shuttle.service.PassService;
import com.ridex.shuttle.repository.RouteFareRepository;
import com.ridex.shuttle.repository.RouteRepository;
import com.ridex.shuttle.repository.ShuttleBookingRepository;
import com.ridex.shuttle.repository.ShuttleScheduleRepository;
import com.ridex.shuttle.service.ShuttleService;

/** Seat inventory, and the race that decides who actually gets 4A. */
@IntegrationTest
class ShuttleBookingTest {

    /**
     * The gateway, stubbed.
     *
     * <p>A pass is online-only - there is nobody to hand cash to when one is bought - so unlike a
     * seat these tests cannot dodge the provider by paying cash.
     */
    @MockitoBean private PaymentProviders paymentProviders;

    @Autowired private ShuttleService shuttleService;
    @Autowired private PassService passService;
    @Autowired private PointsService pointsService;
    @Autowired private RouteRepository routeRepository;
    @Autowired private RouteFareRepository routeFareRepository;
    @Autowired private ShuttleScheduleRepository scheduleRepository;
    @Autowired private PassProductRepository passProductRepository;
    @Autowired private RiderProfileService riderProfileService;
    @Autowired private UserRepository userRepository;
    @Autowired private ShuttleBookingRepository bookingRepository;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private PaymentWebhookService webhooks;

    private Route route;
    private ShuttleSchedule schedule;
    private RouteStop first;
    private RouteStop last;
    private LocalDate serviceDate;

    @BeforeEach
    void setUp() {
        FakeGateway.install(paymentProviders);

        route = new Route();
        // Wide enough not to collide: these tests commit, so yesterday's rows are still here.
        route.setCode("R" + System.nanoTime());
        route.setName("Whitefield to Electronic City");
        for (int i = 0; i < 4; i++) {
            RouteStop stop = new RouteStop();
            stop.setSequence((short) (i + 1));
            stop.setName("Stop " + (i + 1));
            stop.setLatitude(new BigDecimal("12.9" + i));
            stop.setLongitude(new BigDecimal("77.6" + i));
            stop.setOffsetMinutes((short) (i * 15));
            route.addStop(stop);
        }
        routeRepository.save(route);
        first = route.getStops().get(0);
        last = route.getStops().get(3);

        RouteFare fare = new RouteFare();
        fare.setRouteId(route.getId());
        fare.setFromStopId(first.getId());
        fare.setToStopId(last.getId());
        fare.setCurrency("INR");
        fare.setFareMinor(6000);
        routeFareRepository.save(fare);

        schedule = new ShuttleSchedule();
        schedule.setRoute(route);
        schedule.setDepartureTime(LocalTime.of(9, 0));
        schedule.setDaysOfWeek("1,2,3,4,5,6,7");
        schedule.setSeatCapacity((short) 12);
        scheduleRepository.save(schedule);

        serviceDate = LocalDate.now().plusDays(1);
    }

    @Test
    void theSeatMapShowsEverySeatAndWhichAreGone() {
        var before = shuttleService.seatMap(schedule.getId(), serviceDate, null, null, null);
        assertThat(before.seats()).hasSize(12);
        assertThat(before.seatsAvailable()).isEqualTo(12);

        shuttleService.book(newRider(), request("3B"));

        var after = shuttleService.seatMap(schedule.getId(), serviceDate, null, null, null);
        assertThat(after.seatsAvailable()).isEqualTo(11);
        assertThat(after.seats()).filteredOn(seat -> seat.label().equals("3B"))
                .singleElement().extracting(seat -> seat.available()).isEqualTo(false);
    }

    @Test
    void twoRidersTappingTheSameSeatProduceOneBookingAndOneRefusal() throws Exception {
        String riderA = newRider();
        String riderB = newRider();

        AtomicInteger booked = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch startTogether = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        for (String rider : List.of(riderA, riderB)) {
            pool.submit(() -> {
                try {
                    startTogether.await();
                    shuttleService.book(rider, request("3A"));
                    booked.incrementAndGet();
                } catch (ConflictException expected) {
                    refused.incrementAndGet();
                } catch (Throwable other) {
                    unexpected.add(other);
                }
            });
        }

        startTogether.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();

        // Both pass an availability check; the partial unique index decides which insert survives.
        assertThat(unexpected).isEmpty();
        assertThat(booked.get()).as("one seat, one winner").isEqualTo(1);
        assertThat(refused.get()).as("the other is told to pick another").isEqualTo(1);
    }

    @Test
    void aCancelledSeatGoesBackIntoThePool() {
        String rider = newRider();
        var booking = shuttleService.book(rider, request("2C"));

        shuttleService.cancel(rider, booking.id());

        assertThat(shuttleService.seatMap(schedule.getId(), serviceDate, null, null, null).seats())
                .filteredOn(seat -> seat.label().equals("2C"))
                .singleElement().extracting(seat -> seat.available()).isEqualTo(true);
        // And somebody else can now take it.
        assertThat(shuttleService.book(newRider(), request("2C")).seatLabel()).isEqualTo("2C");
    }

    @Test
    void aPassCoversTheFareAndCountsARide() {
        String rider = newRider();

        PassProduct product = weeklyPass();

        // Bought and paid for: a pass covers nothing until the money clears.
        var pass = passService.buy(rider, product.getId(), LocalDate.now(), PaymentMethod.UPI, null);
        passService.confirmPayment(rider, pass.id(), "pay_" + pass.id());
        var booking = shuttleService.book(rider, request("1A"));

        // Covered, so nothing is charged for the seat.
        assertThat(booking.fareMinor()).isZero();
        assertThat(booking.passId()).isNotNull();
        assertThat(passService.mine(rider).get(0).ridesUsed()).isEqualTo(1);
    }

    @Test
    void anUnpaidPassCoversNothing() {
        String rider = newRider();
        PassProduct product = weeklyPass();

        var pass = passService.buy(rider, product.getId(), LocalDate.now(), PaymentMethod.UPI, null);

        // Prepaid: it exists, it has an open checkout, and it buys nothing until the money clears.
        assertThat(pass.status()).isEqualTo("PENDING_PAYMENT");
        assertThat(pass.checkout()).isNotNull();
        assertThat(shuttleService.book(rider, request("1D")).fareMinor()).isEqualTo(6000);
    }

    @Test
    void pointsPayPartOfAPassAndTheGatewayChargesTheRest() {
        String rider = newRider();
        for (int i = 0; i < 30; i++) {
            pointsService.awardForCompletedRide(rider, "seed-" + System.nanoTime());
        }
        PassProduct product = weeklyPass();

        var pass = passService.buy(rider, product.getId(), LocalDate.now(), PaymentMethod.UPI, 500);

        // Points are a discount funded by the platform, so the pass is still worth its full price.
        assertThat(pass.redeemedPoints()).isPositive();
        assertThat(pass.discountMinor()).isPositive();
        assertThat(pass.pricePaidMinor()).isEqualTo(50000);
        // And the gateway is asked for the difference, not the whole price.
        assertThat(pass.checkout().amountMinor())
                .isEqualTo(product.getPriceMinor() - pass.discountMinor());
    }

    @Test
    void withoutAPassThePublishedStopPairFareApplies() {
        assertThat(shuttleService.book(newRider(), request("1B")).fareMinor()).isEqualTo(6000);
    }

    @Test
    void travellingBackwardsAlongTheRouteIsRefused() {
        assertThatThrownBy(() -> shuttleService.book(newRider(), new BookSeatRequest(
                schedule.getId(), serviceDate.toString(), last.getId(), first.getId(), "1C",
                PaymentMethod.UPI, null)))
                .isInstanceOf(ValidationException.class);
    }

    @Test
    void aSeatBeyondTheVehicleIsRefused() {
        // A twelve-seater has no 9D, and selling one strands somebody at the roadside.
        assertThatThrownBy(() -> shuttleService.book(newRider(), request("9D")))
                .isInstanceOf(ValidationException.class);
    }

    @Test
    void aSeatPaidButNeverConfirmedByTheAppIsConfirmedByTheWebhook() {
        var booking = shuttleService.book(newRider(), request("3A"));
        String order = paymentRepository.findByShuttleBookingId(booking.id()).orElseThrow().getProviderPaymentId();

        webhooks.handle(captured("pay_" + booking.id(), order, 6000), "evt_" + booking.id());

        assertThat(bookingRepository.findById(booking.id()).orElseThrow().getPaymentStatus()).isEqualTo("PAID");
    }

    @Test
    void aSeatPaidAfterItsHoldRanOutComesBackAsPointsNotASeat() {
        String rider = newRider();
        var booking = shuttleService.book(rider, request("3B"));
        String order = paymentRepository.findByShuttleBookingId(booking.id()).orElseThrow().getProviderPaymentId();
        var held = bookingRepository.findById(booking.id()).orElseThrow();
        held.setHoldExpiresAt(Instant.now().minusSeconds(1));
        bookingRepository.save(held);
        shuttleService.releaseExpiredHolds();

        webhooks.handle(captured("pay_" + booking.id(), order, 6000), "evt_" + booking.id());

        var after = bookingRepository.findById(booking.id()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo("CANCELLED");
        assertThat(after.getPaymentStatus()).isEqualTo("POINTS_CREDITED");
        // The whole Rs 60 back, at the redemption rate.
        assertThat(pointsService.balance(rider).balance()).isEqualTo(pointsService.pointsFor(6000));
    }

    private static String captured(String paymentId, String orderId, long amount) {
        return """
                {"event":"payment.captured","payload":{"payment":{"entity":
                {"id":"%s","order_id":"%s","amount":%d,"status":"captured"}}}}
                """.formatted(paymentId, orderId, amount);
    }

    private PassProduct weeklyPass() {
        PassProduct product = new PassProduct();
        product.setRoute(route);
        product.setName("Weekly commuter");
        product.setDurationDays((short) 7);
        product.setRideLimit((short) 10);
        product.setCurrency("INR");
        product.setPriceMinor(50000);
        return passProductRepository.save(product);
    }

    private BookSeatRequest request(String seat) {
        // What these tests are about is seat inventory, not payment.
        return new BookSeatRequest(schedule.getId(), serviceDate.toString(),
                first.getId(), last.getId(), seat, PaymentMethod.UPI, null);
    }

    private String newRider() {
        User user = new User();
        user.setEmail("shuttle-" + System.nanoTime() + "@example.com");
        user.setPasswordHash("irrelevant");
        user.setStatus(UserStatus.ACTIVE);
        user.setRoles(EnumSet.of(UserRole.RIDER));
        userRepository.save(user);
        riderProfileService.createFor(user);
        return user.getId();
    }
}
