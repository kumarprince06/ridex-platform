package com.ridex.places.controller;

import com.ridex.places.service.SavedPlaceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ridex.places.dto.SavedPlaceRequest;
import com.ridex.places.dto.SavedPlaceResponse;
import com.ridex.platform.security.JwtPrincipal;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/** Home, work and anywhere else a rider goes often enough to name. */
@Tag(name = "Saved places")
@RestController
@RequestMapping("/api/v1/rider/places")
@RequiredArgsConstructor
@PreAuthorize("hasRole('RIDER')")
public class SavedPlaceController {

    private final SavedPlaceService savedPlaceService;

    @Operation(summary = "List the rider's saved places")
    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    public List<SavedPlaceResponse> mine(@AuthenticationPrincipal JwtPrincipal principal) {
        return savedPlaceService.mine(principal.userId());
    }

    @Operation(summary = "Save a place")
    @PostMapping
    @ResponseStatus(HttpStatus.OK)
    public SavedPlaceResponse save(@AuthenticationPrincipal JwtPrincipal principal,
            @Valid @RequestBody SavedPlaceRequest request) {
        return savedPlaceService.save(principal.userId(), request);
    }

    @Operation(summary = "Delete a saved place")
    @DeleteMapping("/{placeId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal JwtPrincipal principal,
            @PathVariable String placeId) {
        savedPlaceService.delete(principal.userId(), placeId);
    }
}
