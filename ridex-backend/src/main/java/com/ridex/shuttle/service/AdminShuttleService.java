package com.ridex.shuttle.service;

import com.ridex.shuttle.dto.ReturnRouteRequest;
import java.util.HashMap;
import java.time.LocalTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ridex.admin.dto.AdminDepartureResponse;
import com.ridex.driver.service.DriverEligibility;
import com.ridex.shared.exception.ConflictException;
import com.ridex.shared.exception.NotFoundException;
import com.ridex.shared.exception.ValidationException;
import com.ridex.shuttle.entity.Route;
import com.ridex.shuttle.entity.RouteFare;
import com.ridex.shuttle.entity.RouteStop;
import com.ridex.shuttle.entity.ShuttleSchedule;
import com.ridex.shuttle.entity.ShuttleTrip;
import com.ridex.shuttle.dto.AdminRouteResponse;
import com.ridex.shuttle.dto.AdminRouteSummary;
import com.ridex.shuttle.dto.AssignDepartureRequest;
import com.ridex.shuttle.dto.FareMatrixRequest;
import com.ridex.shuttle.dto.FareRequest;
import com.ridex.shuttle.dto.RouteRequest;
import com.ridex.shuttle.dto.ScheduleRequest;
import com.ridex.shuttle.dto.ShuttleLiveResponse;
import com.ridex.shuttle.dto.StopRequest;
import com.ridex.vehicle.repository.DriverVehicleRepository;
import com.ridex.vehicle.entity.DriverVehicle;

import lombok.RequiredArgsConstructor;
import com.ridex.admin.dto.PageResponse;
import com.ridex.shuttle.dto.AdminPassResponse;
import com.ridex.shuttle.dto.PassPricingRequest;
import com.ridex.shuttle.dto.PassPricingResponse;
import com.ridex.shuttle.dto.RoutePassSummary;
import java.util.Comparator;
import org.springframework.data.domain.Page;
import com.ridex.shuttle.repository.RouteFareRepository;
import com.ridex.shuttle.repository.RouteRepository;
import com.ridex.shuttle.repository.RouteStopRepository;
import com.ridex.shuttle.repository.ShuttleBookingRepository;
import com.ridex.shuttle.repository.ShuttleScheduleRepository;
import com.ridex.shuttle.repository.ShuttleTripRepository;

/**
 * Building a shuttle route, for operations.
 *
 * <p>Everything hangs off a route on purpose. A stop with no route is not a place, a fare with no
 * stops is a number, and a schedule with no route has nothing to run along - so this is one service
 * with a route id in every method rather than four CRUD surfaces that can disagree.
 */
@Service
@RequiredArgsConstructor
public class AdminShuttleService {

    private final RouteRepository routeRepository;
    private final RouteStopRepository routeStopRepository;
    private final RouteFareRepository routeFareRepository;
    private final ShuttleScheduleRepository shuttleScheduleRepository;
    private final ShuttleTripRepository shuttleTripRepository;
    private final DriverVehicleRepository driverVehicleRepository;
    private final DriverEligibility driverEligibility;
    private final ShuttleBookingRepository shuttleBookingRepository;
    private final ShuttleCrew shuttleCrew;
    private final ShuttleRunService shuttleRunService;
    private final ShuttleService shuttleService;
    private final PassService passService;

    /** The list. Counts only - the full route comes back when somebody opens one. */
    @Transactional(readOnly = true)
    public Page<AdminRouteSummary> routes(int page, int size) {
        return routeRepository.summaries(
                PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 100)));
    }

    @Transactional(readOnly = true)
    public AdminRouteResponse route(String routeId) {
        return toResponse(requireRoute(routeId));
    }

    @Transactional
    public AdminRouteResponse create(RouteRequest request) {
        String code = request.code().trim().toUpperCase(Locale.ROOT);
        if (routeRepository.existsByCode(code)) {
            throw new ConflictException("A route with that code already exists.");
        }

        Route route = new Route();
        route.setCode(code);
        route.setName(request.name().trim());
        route.setDescription(blankToNull(request.description()));
        route.setActive(request.active());

        return toResponse(routeRepository.save(route));
    }

    /**
     * The same route the other way: stops reversed with the same gaps between them, every fare
     * priced the same in the opposite direction, and a departure at each time given. Created hidden,
     * like any new route, so operations checks it before riders see it.
     */
    @Transactional
    public AdminRouteResponse createReturn(String routeId, ReturnRouteRequest request) {
        Route original = requireRoute(routeId);
        List<RouteStop> stops = routeStopRepository.findByRouteIdOrderBySequenceAsc(routeId);
        if (stops.size() < 2) {
            throw new ValidationException("A route needs two stops before it has a way back.");
        }

        Route back = new Route();
        back.setCode(uniqueCode(returnCode(original.getCode())));
        back.setName(returnName(original.getName(), stops));
        back.setDescription("Return of " + original.getCode());
        back.setActive(false);
        routeRepository.save(back);

        int total = stops.get(stops.size() - 1).getOffsetMinutes();
        Map<String, String> mirrored = new HashMap<>();
        short sequence = 1;
        for (int index = stops.size() - 1; index >= 0; index--) {
            RouteStop from = stops.get(index);
            RouteStop stop = new RouteStop();
            stop.setRoute(back);
            stop.setSequence(sequence++);
            stop.setName(from.getName());
            stop.setLatitude(from.getLatitude());
            stop.setLongitude(from.getLongitude());
            stop.setOffsetMinutes((short) (total - from.getOffsetMinutes()));
            routeStopRepository.save(stop);
            mirrored.put(from.getId(), stop.getId());
        }

        for (RouteFare fare : routeFareRepository.findByRouteId(routeId)) {
            RouteFare reverse = new RouteFare();
            reverse.setRouteId(back.getId());
            reverse.setFromStopId(mirrored.get(fare.getToStopId()));
            reverse.setToStopId(mirrored.get(fare.getFromStopId()));
            reverse.setCurrency(fare.getCurrency());
            reverse.setFareMinor(fare.getFareMinor());
            routeFareRepository.save(reverse);
        }

        // The vehicle and running days of the original's first departure: the same bus goes home.
        ShuttleSchedule template = shuttleScheduleRepository.findByRouteIdOrderByDepartureTimeAsc(routeId).stream()
                .findFirst().orElse(null);
        for (LocalTime time : request.departureTimes()) {
            ShuttleSchedule schedule = new ShuttleSchedule();
            schedule.setRoute(back);
            schedule.setDepartureTime(time);
            schedule.setDaysOfWeek(template == null ? "1,2,3,4,5,6" : template.getDaysOfWeek());
            schedule.setSeatCapacity(template == null ? 40 : template.getSeatCapacity());
            schedule.setSeatsPerRow(template == null ? SeatMap.DEFAULT_SEATS_PER_ROW : template.getSeatsPerRow());
            shuttleScheduleRepository.save(schedule);
        }
        return toResponse(requireRoute(back.getId()));
    }

    /** BALLY_ECOSPACE comes back as ECOSPACE_BALLY; a one-word code gets _R. */
    private static String returnCode(String code) {
        String[] parts = code.split("_");
        String flipped = parts.length == 2 ? parts[1] + "_" + parts[0] : code + "_R";
        return flipped.length() > 20 ? flipped.substring(0, 20) : flipped;
    }

    private String uniqueCode(String base) {
        String code = base;
        for (int attempt = 2; routeRepository.existsByCode(code); attempt++) {
            String suffix = "_" + attempt;
            code = base.substring(0, Math.min(base.length(), 20 - suffix.length())) + suffix;
        }
        return code;
    }

    /** "Bally to Ecospace" becomes "Ecospace to Bally"; anything else is named by its end stops. */
    private static String returnName(String name, List<RouteStop> stops) {
        for (String joiner : List.of(" to ", " – ", " - ")) {
            int at = name.indexOf(joiner);
            if (at > 0) {
                String rest = name.substring(at + joiner.length());
                // "Bally – Ecospace (via Airport)" keeps its note on the end.
                int note = rest.indexOf(" (");
                String end = note > 0 ? rest.substring(0, note) : rest;
                String tail = note > 0 ? rest.substring(note) : "";
                return end + joiner + name.substring(0, at) + tail;
            }
        }
        return stops.get(stops.size() - 1).getName() + " to " + stops.get(0).getName();
    }

    /** The code is not editable: it is printed on tickets and quoted in operations chatter. */
    @Transactional
    public AdminRouteResponse update(String routeId, RouteRequest request) {
        Route route = requireRoute(routeId);
        route.setName(request.name().trim());
        route.setDescription(blankToNull(request.description()));
        route.setActive(request.active());
        return toResponse(routeRepository.save(route));
    }

    /**
     * Adds a stop at the end, or straight after another one ({@code afterSequence}, 0 for the very
     * front). Fares are keyed on stop ids, not positions, so every existing fare still describes the
     * same journey; bookings are renumbered with the stops so seat overlaps stay exact.
     */
    @Transactional
    public AdminRouteResponse addStop(String routeId, StopRequest request, Integer afterSequence) {
        Route route = requireRoute(routeId);
        List<RouteStop> existing = routeStopRepository.findByRouteIdOrderBySequenceAsc(routeId);
        int after = afterSequence == null ? existing.size() : afterSequence;
        if (after < 0 || after > existing.size()) {
            throw new ValidationException("There is no stop %d on this route.".formatted(after));
        }
        requireInOrder(existing, after, after + 1, request.offsetMinutes());
        if (after < existing.size()) {
            refuseWhileRunning(routeId);
            routeStopRepository.openGapAfter(routeId, after);
        }

        RouteStop stop = new RouteStop();
        stop.setRoute(route);
        stop.setSequence((short) (after + 1));
        stop.setName(request.name().trim());
        stop.setLatitude(request.latitude());
        stop.setLongitude(request.longitude());
        stop.setOffsetMinutes((short) request.offsetMinutes());
        routeStopRepository.saveAndFlush(stop);
        routeStopRepository.renumber(routeId);

        return toResponse(requireRoute(routeId));
    }

    /**
     * Removes a route that never carried anyone: its stops, fares, timetable and empty departures go
     * with it. A route with bookings or passes is refused - hide it from riders instead.
     */
    @Transactional
    public void deleteRoute(String routeId) {
        Route route = requireRoute(routeId);
        if (routeRepository.hasRiderHistory(routeId)) {
            throw new ConflictException(
                    "Riders have booked %s, so it cannot be deleted. Hide it from riders instead.".formatted(route.getName()));
        }
        routeRepository.deleteWithEverything(routeId);
    }

    @Transactional(readOnly = true)
    public List<RoutePassSummary> passOverview() {
        return passService.overview(routeRepository.findAllByOrderByNameAsc());
    }

    @Transactional(readOnly = true)
    public PageResponse<AdminPassResponse> soldPasses(int page, int size) {
        return passService.sold(page, size);
    }

    @Transactional(readOnly = true)
    public PassPricingResponse passPricing(String routeId) {
        requireRoute(routeId);
        return passService.pricing(routeId);
    }

    @Transactional
    public PassPricingResponse setPassPricing(String routeId,
            PassPricingRequest request) {
        return passService.setPricing(requireRoute(routeId), request);
    }

    /** A stop's name, pin or timing. Its place in the order does not change. */
    @Transactional
    public AdminRouteResponse updateStop(String routeId, String stopId, StopRequest request) {
        List<RouteStop> existing = routeStopRepository.findByRouteIdOrderBySequenceAsc(routeId);
        RouteStop stop = requireStopOnRoute(routeId, stopId);
        int index = existing.indexOf(stop);
        requireInOrder(existing, index, index + 2, request.offsetMinutes());

        stop.setName(request.name().trim());
        stop.setLatitude(request.latitude());
        stop.setLongitude(request.longitude());
        stop.setOffsetMinutes((short) request.offsetMinutes());
        routeStopRepository.save(stop);
        return toResponse(requireRoute(routeId));
    }

    /**
     * Removes a stop and the fares that quote it. Refused for a stop anyone has ever booked: those
     * tickets and receipts name it, so it stays - rename it or pause the route instead.
     */
    @Transactional
    public AdminRouteResponse removeStop(String routeId, String stopId) {
        RouteStop stop = requireStopOnRoute(routeId, stopId);
        if (shuttleBookingRepository.everUsedStop(stopId)) {
            throw new ConflictException(
                    "%s has bookings against it, so it cannot be deleted. Rename it or move its pin instead."
                            .formatted(stop.getName()));
        }
        refuseWhileRunning(routeId);

        routeFareRepository.deleteAll(routeFareRepository.findByRouteId(routeId).stream()
                .filter(fare -> fare.getFromStopId().equals(stopId) || fare.getToStopId().equals(stopId))
                .toList());
        routeStopRepository.delete(stop);
        routeStopRepository.flush();
        routeStopRepository.renumber(routeId);
        return toResponse(requireRoute(routeId));
    }

    /**
     * Minutes only run forwards along a route: a stop must come after the one before it and before
     * the one after it, or the arrival board shows the shuttle reaching them out of order.
     *
     * @param before index in {@code stops} of the stop before (its position, 1-based), 0 for none
     * @param nextIndex 1-based position of the stop after, beyond the list for none
     */
    private static void requireInOrder(List<RouteStop> stops, int before, int nextIndex, int offsetMinutes) {
        if (before > 0) {
            RouteStop previous = stops.get(before - 1);
            if (offsetMinutes <= previous.getOffsetMinutes()) {
                throw new ValidationException("This stop must be later than %s, which is %d minutes in."
                        .formatted(previous.getName(), previous.getOffsetMinutes()));
            }
        } else if (offsetMinutes != 0 && stops.isEmpty()) {
            throw new ValidationException("The first stop is where the shuttle leaves from, at 0 minutes.");
        }
        if (nextIndex <= stops.size()) {
            RouteStop next = stops.get(nextIndex - 1);
            if (offsetMinutes >= next.getOffsetMinutes()) {
                throw new ValidationException("This stop must be earlier than %s, which is %d minutes in."
                        .formatted(next.getName(), next.getOffsetMinutes()));
            }
        }
    }

    private void refuseWhileRunning(String routeId) {
        if (shuttleTripRepository.anyRunningOnRoute(routeId)) {
            throw new ConflictException("A shuttle is running on this route right now. Change its stops once it finishes.");
        }
    }

    /** Upsert: the pair is unique, so setting the same leg twice is a correction, not a duplicate. */
    @Transactional
    public AdminRouteResponse setFare(String routeId, FareRequest request) {
        requireRoute(routeId);

        if (request.fromStopId().equals(request.toStopId())) {
            throw new ValidationException("A fare needs two different stops.");
        }

        RouteStop from = requireStopOnRoute(routeId, request.fromStopId());
        RouteStop to = requireStopOnRoute(routeId, request.toStopId());

        // Forwards only. A fare priced backwards would sell a seat for a journey the shuttle does
        // not make.
        if (from.getSequence() >= to.getSequence()) {
            throw new ValidationException("The shuttle travels from %s to %s, not the other way."
                    .formatted(to.getName(), from.getName()));
        }

        RouteFare fare = routeFareRepository
                .findByRouteIdAndFromStopIdAndToStopId(routeId, from.getId(), to.getId())
                .orElseGet(() -> {
                    RouteFare fresh = new RouteFare();
                    fresh.setRouteId(routeId);
                    fresh.setFromStopId(from.getId());
                    fresh.setToStopId(to.getId());
                    return fresh;
                });

        fare.setCurrency(request.currency().toUpperCase(Locale.ROOT));
        fare.setFareMinor(request.fareMinor());
        routeFareRepository.save(fare);

        return toResponse(requireRoute(routeId));
    }

    /**
     * Saves the whole fare table at once.
     *
     * <p>Validated as a set before anything is written: a matrix with one backwards leg in it is
     * rejected whole, rather than half-saved with the operator left guessing which cells landed.
     */
    @Transactional
    public AdminRouteResponse setFares(String routeId, FareMatrixRequest request) {
        requireRoute(routeId);

        Map<String, RouteStop> stops = routeStopRepository
                .findByRouteIdOrderBySequenceAsc(routeId).stream()
                .collect(Collectors.toMap(RouteStop::getId, stop -> stop));

        for (FareMatrixRequest.Leg leg : request.fares()) {
            RouteStop from = stops.get(leg.fromStopId());
            RouteStop to = stops.get(leg.toStopId());

            if (from == null || to == null) {
                throw new NotFoundException("That stop is not on this route.");
            }
            if (from.getSequence() >= to.getSequence()) {
                throw new ValidationException("The shuttle travels from %s to %s, not the other way."
                        .formatted(to.getName(), from.getName()));
            }
        }

        String currency = request.currency().toUpperCase(Locale.ROOT);
        Map<String, RouteFare> existing = routeFareRepository.findByRouteId(routeId).stream()
                .collect(Collectors.toMap(fare -> key(fare.getFromStopId(), fare.getToStopId()),
                        fare -> fare));

        for (FareMatrixRequest.Leg leg : request.fares()) {
            RouteFare fare = existing.remove(key(leg.fromStopId(), leg.toStopId()));
            if (fare == null) {
                fare = new RouteFare();
                fare.setRouteId(routeId);
                fare.setFromStopId(leg.fromStopId());
                fare.setToStopId(leg.toStopId());
            }
            fare.setCurrency(currency);
            fare.setFareMinor(leg.fareMinor());
            routeFareRepository.save(fare);
        }

        // Whatever is left was on the route and is not in the submitted table: those legs are no
        // longer sold. Bookings keep their own fare_minor, so history is not touched by this.
        routeFareRepository.deleteAll(existing.values());

        return toResponse(requireRoute(routeId));
    }

    private static String key(String fromStopId, String toStopId) {
        return fromStopId + '>' + toStopId;
    }

    @Transactional
    public AdminRouteResponse removeFare(String routeId, String fareId) {
        RouteFare fare = routeFareRepository.findById(fareId)
                .orElseThrow(() -> new NotFoundException("No such fare."));
        if (!fare.getRouteId().equals(routeId)) {
            throw new NotFoundException("That fare is not on this route.");
        }
        routeFareRepository.delete(fare);
        return toResponse(requireRoute(routeId));
    }

    @Transactional
    public AdminRouteResponse addSchedule(String routeId, ScheduleRequest request) {
        Route route = requireRoute(routeId);

        if (routeStopRepository.findByRouteIdOrderBySequenceAsc(routeId).size() < 2) {
            throw new ConflictException("Add at least two stops before scheduling departures.");
        }

        ShuttleSchedule schedule = new ShuttleSchedule();
        schedule.setRoute(route);
        schedule.setDepartureTime(request.departureTime());
        schedule.setDaysOfWeek(request.daysOfWeek() == null ? "1,2,3,4,5" : request.daysOfWeek());
        schedule.setSeatCapacity((short) request.seatCapacity());
        schedule.setSeatsPerRow((short) request.seatsPerRow());
        schedule.setActive(request.active());
        shuttleScheduleRepository.save(schedule);

        return toResponse(requireRoute(routeId));
    }

    /**
     * Capacity and layout changes apply to future departures only.
     *
     * <p>A materialised trip keeps the capacity it was created with: seats on it are already sold,
     * and shrinking it would oversell a bus that is running tomorrow morning.
     */
    @Transactional
    public AdminRouteResponse updateSchedule(String routeId, String scheduleId,
            ScheduleRequest request) {
        ShuttleSchedule schedule = shuttleScheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new NotFoundException("No such schedule."));
        if (!schedule.getRoute().getId().equals(routeId)) {
            throw new NotFoundException("That schedule is not on this route.");
        }

        schedule.setDepartureTime(request.departureTime());
        schedule.setDaysOfWeek(request.daysOfWeek() == null ? schedule.getDaysOfWeek() : request.daysOfWeek());
        schedule.setSeatCapacity((short) request.seatCapacity());
        schedule.setSeatsPerRow((short) request.seatsPerRow());
        schedule.setActive(request.active());
        shuttleScheduleRepository.save(schedule);

        return toResponse(requireRoute(routeId));
    }

    /**
     * Puts a driver and a vehicle on one departure.
     *
     * <p>The columns have existed since V17 and nothing has ever written them, so every shuttle
     * seat sold so far has been on a bus with nobody driving it.
     */
    /**
     * Every departure the timetable runs on one date, sold or not, with who is on each. The empty
     * ones matter as much: they still need a driver.
     */
    @Transactional
    public List<AdminDepartureResponse> departures(LocalDate serviceDate) {
        return shuttleService.departuresOn(serviceDate).stream()
                .sorted(Comparator.comparing(ShuttleTrip::getDepartsAt))
                .map(this::toDeparture)
                .toList();
    }

    @Transactional(readOnly = true)
    public AdminDepartureResponse departure(String shuttleTripId) {
        return toDeparture(shuttleTripRepository.findById(shuttleTripId)
                .orElseThrow(() -> new NotFoundException("No such departure.")));
    }

    private AdminDepartureResponse toDeparture(ShuttleTrip trip) {
        var stops = routeStopRepository
                .findByRouteIdOrderBySequenceAsc(trip.getSchedule().getRoute().getId()).stream()
                .collect(Collectors.toMap(RouteStop::getId, RouteStop::getName));

        var bookings = shuttleBookingRepository.everySeatOn(trip.getId());
        var crew = shuttleCrew.of(trip.getDriverId(), trip.getVehicleId());

        var seats = bookings.stream()
                .map(booking -> new AdminDepartureResponse.Seat(
                        booking.getId(),
                        booking.getSeatLabel(),
                        // Ops falls back to the email: they are looking somebody up, not greeting them.
                        booking.getRider().getUser().displayName()
                                .orElseGet(() -> booking.getRider().getUser().getEmail()),
                        booking.getRider().getUser().getEmail(),
                        stops.get(booking.getBoardingStopId()),
                        stops.get(booking.getAlightingStopId()),
                        booking.getStatus(),
                        booking.getPaymentStatus(),
                        booking.getBoardedAt()))
                .toList();

        ShuttleLiveResponse live = shuttleRunService.snapshot(trip);
        return new AdminDepartureResponse(
                trip.getId(),
                trip.getSchedule().getId(),
                trip.getSchedule().getRoute().getName(),
                trip.getDepartsAt(),
                trip.getSeatCapacity(),
                (int) bookings.stream().filter(b -> !"CANCELLED".equals(b.getStatus())).count(),
                (int) bookings.stream().filter(b -> "CANCELLED".equals(b.getStatus())).count(),
                (int) bookings.stream().filter(b -> b.getBoardedAt() != null).count(),
                trip.getDriverId(),
                crew == null ? null : crew.driverName(),
                crew == null ? null : crew.vehicle(),
                crew == null ? null : crew.registrationNumber(),
                trip.getStatus(),
                live.stops().stream().filter(stop -> "CURRENT".equals(stop.state()))
                        .map(ShuttleLiveResponse.Stop::name).findFirst().orElse(null),
                live.delayMinutes(),
                seats);
    }


    @Transactional
    public void assignDeparture(String scheduleId, LocalDate serviceDate,
            AssignDepartureRequest request) {
        ShuttleTrip trip = shuttleService.departuresOn(serviceDate).stream()
                .filter(candidate -> candidate.getSchedule().getId().equals(scheduleId))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("That departure does not run on that day."));

        DriverVehicle vehicle = checkCrew(request.driverId(), request.vehicleId(), trip.getSeatCapacity());
        trip.setDriverId(request.driverId());
        trip.setVehicleId(vehicle.getId());
        shuttleTripRepository.save(trip);
    }

    /**
     * The driver and vehicle a departure time normally runs with, so operations is not picking the
     * crew for the 08:00 every single day. Upcoming days that have nobody yet are filled in; a day
     * already crewed on the Today board keeps its crew.
     */
    @Transactional
    public AdminRouteResponse setRegularCrew(String routeId, String scheduleId, AssignDepartureRequest request) {
        ShuttleSchedule schedule = requireScheduleOnRoute(routeId, scheduleId);
        if (request == null) {
            schedule.setDriverId(null);
            schedule.setVehicleId(null);
        } else {
            DriverVehicle vehicle = checkCrew(request.driverId(), request.vehicleId(), schedule.getSeatCapacity());
            schedule.setDriverId(request.driverId());
            schedule.setVehicleId(vehicle.getId());
            for (ShuttleTrip trip : shuttleTripRepository.findUpcomingUncrewed(scheduleId, Instant.now())) {
                trip.setDriverId(request.driverId());
                trip.setVehicleId(vehicle.getId());
                shuttleTripRepository.save(trip);
            }
        }
        shuttleScheduleRepository.save(schedule);
        return toResponse(requireRoute(routeId));
    }

    /** An approved driver with valid papers, in their own vehicle, with a seat for everyone sold. */
    private DriverVehicle checkCrew(String driverId, String vehicleId, int seatCapacity) {
        String blocked = driverEligibility.blockedReason(driverId);
        if (blocked != null) {
            throw new ConflictException(blocked);
        }
        DriverVehicle vehicle = driverVehicleRepository.findById(vehicleId)
                .orElseThrow(() -> new NotFoundException("No such vehicle."));
        if (!vehicle.getDriver().getId().equals(driverId)) {
            throw new ValidationException("That vehicle belongs to another driver.");
        }
        // Seats are sold against the schedule's capacity. A smaller vehicle means somebody who paid does not get on.
        if (vehicle.getSeatCapacity() < seatCapacity) {
            throw new ValidationException("That vehicle seats %d, and %d seats are scheduled."
                    .formatted(vehicle.getSeatCapacity(), seatCapacity));
        }
        return vehicle;
    }

    private String crewLabel(ShuttleSchedule schedule) {
        if (schedule.getDriverId() == null) {
            return null;
        }
        var crew = shuttleCrew.of(schedule.getDriverId(), schedule.getVehicleId());
        return crew == null ? null : crew.driverName() + " · " + crew.registrationNumber();
    }

    private ShuttleSchedule requireScheduleOnRoute(String routeId, String scheduleId) {
        return shuttleScheduleRepository.findById(scheduleId)
                .filter(schedule -> schedule.getRoute().getId().equals(routeId))
                .orElseThrow(() -> new NotFoundException("That departure is not on this route."));
    }

    private Route requireRoute(String routeId) {
        return routeRepository.findById(routeId)
                .orElseThrow(() -> new NotFoundException("No such route."));
    }

    private RouteStop requireStopOnRoute(String routeId, String stopId) {
        return routeStopRepository.findByRouteIdOrderBySequenceAsc(routeId).stream()
                .filter(stop -> stop.getId().equals(stopId))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("That stop is not on this route."));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private AdminRouteResponse toResponse(Route route) {
        List<AdminRouteResponse.Stop> stops =
                routeStopRepository.findByRouteIdOrderBySequenceAsc(route.getId()).stream()
                        .map(stop -> new AdminRouteResponse.Stop(
                                stop.getId(),
                                stop.getSequence(),
                                stop.getName(),
                                stop.getLatitude().toPlainString(),
                                stop.getLongitude().toPlainString(),
                                stop.getOffsetMinutes()))
                        .toList();

        List<AdminRouteResponse.Fare> fares = routeFareRepository.findByRouteId(route.getId()).stream()
                .map(fare -> new AdminRouteResponse.Fare(
                        fare.getId(), fare.getFromStopId(), fare.getToStopId(),
                        fare.getCurrency(), fare.getFareMinor()))
                .toList();

        List<AdminRouteResponse.Schedule> schedules =
                shuttleScheduleRepository.findByRouteIdOrderByDepartureTimeAsc(route.getId()).stream()
                        .map(schedule -> new AdminRouteResponse.Schedule(
                                schedule.getId(),
                                schedule.getDepartureTime(),
                                schedule.getDaysOfWeek(),
                                schedule.getSeatCapacity(),
                                schedule.getSeatsPerRow(),
                                schedule.isActive(),
                                schedule.getDriverId(),
                                schedule.getVehicleId(),
                                crewLabel(schedule)))
                        .toList();

        return new AdminRouteResponse(
                route.getId(), route.getCode(), route.getName(), route.getDescription(),
                route.isActive(), stops, fares, schedules);
    }
}
