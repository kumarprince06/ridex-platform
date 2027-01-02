package com.ridex.admin.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.function.Function;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import com.ridex.admin.dto.PageResponse;
import com.ridex.driver.dto.ReviewDecisionRequest;
import com.ridex.payment.service.PayoutService;
import com.ridex.payment.enums.PayoutStatus;
import com.ridex.payment.dto.PayoutResponse;
import com.ridex.payment.dto.SettlePayoutRequest;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import com.ridex.admin.service.Audited;

/**
 * Payouts, for finance.
 *
 * <p>Operations cannot reach any of this. Approving a driver and moving money to them are separate
 * decisions on purpose (docs/07) - the same person doing both is how a platform gets robbed.
 */
@Tag(name = "Admin: payouts")
@RestController
@RequestMapping("/api/v1/admin/payouts")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('FINANCE', 'SUPER_ADMIN')")
public class AdminPayoutController {

    private final PayoutService payoutService;

    @Operation(summary = "List driver payouts")
    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    public PageResponse<PayoutResponse> list(
            @RequestParam(required = false) PayoutStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        var result = payoutService.list(status, page, size);
        return PageResponse.of(result, Function.identity());
    }

    /** One payout per driver with money owed. Safe to run twice - the second run finds nothing. */
    @Operation(summary = "Create a payout for every driver with money owed")
    @PostMapping("/run")
    @ResponseStatus(HttpStatus.CREATED)
    @Audited(action = "PAYOUT_BATCH_RUN", targetType = "PAYOUT")
    public List<PayoutResponse> run() {
        return payoutService.runBatch();
    }

    @Operation(summary = "Mark a payout as sent to the bank")
    @PostMapping("/{payoutId}/send")
    @ResponseStatus(HttpStatus.OK)
    @Audited(action = "PAYOUT_SENT", targetType = "PAYOUT")
    public PayoutResponse send(@PathVariable String payoutId) {
        return payoutService.markProcessing(payoutId);
    }

    @Operation(summary = "Mark a payout as settled")
    @PostMapping("/{payoutId}/settle")
    @ResponseStatus(HttpStatus.OK)
    @Audited(action = "PAYOUT_SETTLED", targetType = "PAYOUT")
    public PayoutResponse settle(@PathVariable String payoutId,
            @Valid @RequestBody SettlePayoutRequest request) {
        return payoutService.markPaid(payoutId, request.reference());
    }

    @Operation(summary = "Mark a payout as failed")
    @PostMapping("/{payoutId}/fail")
    @ResponseStatus(HttpStatus.OK)
    @Audited(action = "PAYOUT_FAILED", targetType = "PAYOUT")
    public PayoutResponse fail(@PathVariable String payoutId,
            @Valid @RequestBody ReviewDecisionRequest request) {
        return payoutService.markFailed(payoutId, request.reason());
    }
}
