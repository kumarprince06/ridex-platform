package com.ridex.maps.model;

public record GeoLocation(
        double latitude,
        double longitude,
        String formattedAddress) {
}
