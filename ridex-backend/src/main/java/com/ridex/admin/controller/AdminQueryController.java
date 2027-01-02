package com.ridex.admin.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import jakarta.validation.Valid;
import com.ridex.platform.security.JwtPrincipal;
import com.ridex.admin.dto.StaffRoleRequest;
import com.ridex.admin.dto.StaffInvitedResponse;
import com.ridex.admin.dto.InviteStaffRequest;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.bind.annotation.PathVariable;

import com.ridex.admin.dto.*;
import com.ridex.driver.enums.DriverOnboardingStatus;
import com.ridex.payment.enums.PaymentStatus;
import com.ridex.ride.enums.RideStatus;

import lombok.RequiredArgsConstructor;
import com.ridex.admin.dto.StaffResponse;
import com.ridex.admin.dto.SearchHit;
import com.ridex.admin.repository.AdminMoneyQueries;
import com.ridex.admin.repository.AdminOverviewQueries;
import com.ridex.admin.repository.AdminPeopleQueries;
import com.ridex.admin.repository.AdminRideQueries;
import com.ridex.admin.service.AdminSearch;
import com.ridex.admin.service.Audited;
import com.ridex.admin.service.StaffService;

/**
 * Read-only operations views.
 *
 * <p>Support can read people and trips, because that is what a case needs. It cannot approve a
 * driver or move money - docs/07 keeps case handling and financial authority apart, and one person
 * holding both is the standard internal-fraud pattern in a marketplace.
 */
@Tag(name = "Admin: search and detail")
@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('SUPPORT', 'OPS_ADMIN', 'SUPER_ADMIN')")
public class AdminQueryController {

    private final AdminOverviewQueries overview;
    private final AdminPeopleQueries people;
    private final AdminRideQueries rides;
    private final AdminMoneyQueries money;
    private final AdminSearch adminSearch;
    private final StaffService staffService;

    @Operation(summary = "Get the operations dashboard figures")
    @GetMapping("/dashboard")
    @ResponseStatus(HttpStatus.OK)
    public DashboardResponse dashboard() {
        return overview.dashboard();
    }

    @Operation(summary = "Get ride and revenue analytics")
    @GetMapping("/analytics")
    @ResponseStatus(HttpStatus.OK)
    public AnalyticsResponse analytics(@RequestParam(defaultValue = "14") int days) {
        return overview.analytics(days);
    }

    @Operation(summary = "Search riders")
    @GetMapping("/riders")
    @ResponseStatus(HttpStatus.OK)
    public PageResponse<AdminRiderResponse> riders(
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return people.riders(q, page, size);
    }

    @Operation(summary = "Search drivers")
    @GetMapping("/drivers")
    @ResponseStatus(HttpStatus.OK)
    public PageResponse<AdminDriverResponse> drivers(
            @RequestParam(required = false) DriverOnboardingStatus status,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return people.drivers(status, q, page, size);
    }

    /** The live map: who is on duty, where, and whether they are carrying somebody. */
    @Operation(summary = "List on-duty drivers with their positions for the live map")
    @GetMapping("/drivers/live")
    @ResponseStatus(HttpStatus.OK)
    public List<LiveDriverResponse> liveDrivers() {
        return people.liveDrivers();
    }

    @Operation(summary = "Get one driver's full record")
    @GetMapping("/drivers/{driverId}")
    @ResponseStatus(HttpStatus.OK)
    public AdminDriverResponse driver(@PathVariable String driverId) {
        return people.driver(driverId);
    }

    @Operation(summary = "Get one payment's detail")
    @GetMapping("/payments/{paymentId}")
    @ResponseStatus(HttpStatus.OK)
    public AdminPaymentDetailResponse payment(
            @PathVariable String paymentId) {
        return money.payment(paymentId);
    }

    @Operation(summary = "Get one ride's full record: timeline, fare and people")
    @GetMapping("/trips/{rideId}")
    @ResponseStatus(HttpStatus.OK)
    public AdminTripDetailResponse trip(
            @PathVariable String rideId) {
        return rides.trip(rideId);
    }

    @Operation(summary = "Get one rider's full record")
    @GetMapping("/riders/{riderId}")
    @ResponseStatus(HttpStatus.OK)
    public AdminRiderDetailResponse rider(
            @PathVariable String riderId) {
        return people.rider(riderId);
    }

    @Operation(summary = "Search rides")
    @GetMapping("/trips")
    @ResponseStatus(HttpStatus.OK)
    public PageResponse<AdminTripResponse> trips(
            @RequestParam(required = false) RideStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return rides.trips(status, page, size);
    }

    // Finance and operations see money; support does not. One person holding both case handling
    // and financial authority is the standard internal-fraud pattern in a marketplace.
    @Operation(summary = "Search payments")
    @GetMapping("/payments")
    @PreAuthorize("hasAnyRole('OPS_ADMIN', 'SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.OK)
    public PageResponse<AdminPaymentResponse> payments(
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return money.payments(status, page, size);
    }

    @Operation(summary = "Invite a staff member")
    @PostMapping("/staff")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    @Audited(action = "STAFF_INVITED", targetType = "USER")
    public StaffInvitedResponse inviteStaff(@Valid @RequestBody InviteStaffRequest request) {
        return staffService.invite(request);
    }

    @Operation(summary = "Change a staff member's role")
    @PutMapping("/staff/{userId}/role")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.OK)
    @Audited(action = "STAFF_ROLE_CHANGED", targetType = "USER")
    public StaffResponse changeStaffRole(@PathVariable String userId, @AuthenticationPrincipal JwtPrincipal principal,
            @Valid @RequestBody StaffRoleRequest request) {
        return staffService.changeRole(principal.userId(), userId, request.role());
    }

    @Operation(summary = "Enable or disable a staff account")
    @PutMapping("/staff/{userId}/enabled/{enabled}")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.OK)
    @Audited(action = "STAFF_ACCESS_CHANGED", targetType = "USER")
    public StaffResponse setStaffEnabled(@PathVariable String userId, @PathVariable boolean enabled,
            @AuthenticationPrincipal JwtPrincipal principal) {
        return staffService.setEnabled(principal.userId(), userId, enabled);
    }

    @Operation(summary = "Search across people, rides, payments, routes and tickets")
    @GetMapping("/search")
    @ResponseStatus(HttpStatus.OK)
    public List<SearchHit> search(@RequestParam(defaultValue = "") String q) {
        return adminSearch.search(q);
    }

    @Operation(summary = "List staff accounts")
    @GetMapping("/staff")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.OK)
    public List<StaffResponse> staff() {
        return people.staff();
    }

    // Super admin only: the audit log records what everyone else did, so it is not something an
    // ordinary operator should be reading over.
    @Operation(summary = "Read the audit log")
    @GetMapping("/audit")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.OK)
    public PageResponse<AuditLogResponse> auditLog(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return overview.auditLog(page, size);
    }
}
