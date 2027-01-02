package com.ridex.notification.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ridex.notification.dto.NotificationPreferenceResponse;
import com.ridex.notification.dto.NotificationResponse;
import com.ridex.notification.dto.UpdatePreferencesRequest;
import com.ridex.platform.security.JwtPrincipal;

import jakarta.validation.Valid;

import lombok.RequiredArgsConstructor;
import com.ridex.notification.service.NotificationFeedService;

/**
 * The notification feed, for whoever is holding the phone.
 *
 * <p>Not role-restricted: riders and drivers both have one, and the rows are scoped to the token.
 */
@Tag(name = "Notifications")
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationFeedService feed;

    @Operation(summary = "List the caller's notifications")
    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    public List<NotificationResponse> mine(@AuthenticationPrincipal JwtPrincipal principal) {
        return feed.mine(principal.userId());
    }

    @Operation(summary = "Count unread notifications")
    @GetMapping("/unread-count")
    @ResponseStatus(HttpStatus.OK)
    public Map<String, Long> unread(@AuthenticationPrincipal JwtPrincipal principal) {
        return Map.of("unread", feed.unreadCount(principal.userId()));
    }

    @Operation(summary = "Get notification preferences")
    @GetMapping("/preferences")
    @ResponseStatus(HttpStatus.OK)
    public NotificationPreferenceResponse preferences(
            @AuthenticationPrincipal JwtPrincipal principal) {
        return feed.preferences(principal.userId());
    }

    @Operation(summary = "Update notification preferences")
    @PutMapping("/preferences")
    @ResponseStatus(HttpStatus.OK)
    public NotificationPreferenceResponse updatePreferences(
            @AuthenticationPrincipal JwtPrincipal principal,
            @Valid @RequestBody UpdatePreferencesRequest request) {
        return feed.updatePreferences(principal.userId(), request);
    }

    @Operation(summary = "Mark notifications as read")
    @PostMapping("/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(@AuthenticationPrincipal JwtPrincipal principal) {
        feed.markAllRead(principal.userId());
    }
}
