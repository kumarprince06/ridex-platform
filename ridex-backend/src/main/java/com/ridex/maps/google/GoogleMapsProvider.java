package com.ridex.maps.google;

import com.ridex.maps.service.DailyCallBudget;
import com.ridex.maps.service.MapsProvider;
import com.ridex.maps.model.GeoLocation;
import com.ridex.maps.model.RouteEstimate;

import java.net.URI;
import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.ridex.shared.exception.NotFoundException;
import com.ridex.shared.exception.ProviderUnavailableException;
import com.ridex.shared.exception.ValidationException;

import lombok.RequiredArgsConstructor;

// Ordered ahead of the free geocoder: when a key is configured, Google's ranking and coverage are
// what was paid for.
@Service
@org.springframework.core.annotation.Order(1)
@RequiredArgsConstructor
public class GoogleMapsProvider implements MapsProvider {

    private static final String GEOCODE_PATH = "/maps/api/geocode/json";
    private static final String DISTANCE_MATRIX_PATH = "/maps/api/distancematrix/json";

    private final GoogleMapsProperties properties;
    private final DailyCallBudget dailyCallBudget;

    @Override
    public boolean isConfigured() {
        String apiKey = properties.getApiKey();
        return apiKey != null && !apiKey.isBlank();
    }

    @Override
    public boolean canGeocode() {
        return isConfigured();
    }

    @Override
    public boolean canRoute() {
        return isConfigured();
    }

    @Override
    public GeoLocation geocode(String query) {
        List<GeoLocation> results = geocodeAll(query, 1);
        if (results.isEmpty()) {
            throw new NotFoundException("No place found for that search.");
        }
        return results.get(0);
    }

    /**
     * Google does not answer place search here, so the free geocoder does.
     *
     * <p>Geocoding resolves one address to one point - ask it for "Big Bazaar" and it returns
     * nothing, because that is a shop name and not an address. A "where to?" box needs the Places
     * API, which is a separate product this project has not enabled, and which bills per keystroke
     * rather than per trip.
     *
     * <p>Unavailable rather than empty, so the caller falls through instead of showing a rider an
     * empty list. Enable Places and this method is where it goes.
     */
    @Override
    public List<GeoLocation> search(String query, int limit) {
        throw new ProviderUnavailableException("Google is used for geocoding and routing, not place search.");
    }

    @Override
    public GeoLocation reverse(double latitude, double longitude) {
        if (!isConfigured()) {
            throw new ProviderUnavailableException("Google Maps API key is not configured");
        }
        requireBudget();

        String uri = String.format("%s?latlng=%s,%s&key=%s",
                GEOCODE_PATH, latitude, longitude, properties.getApiKey());

        try {
            GoogleGeocodeResponse response = restClient().get()
                    .uri(uri)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(GoogleGeocodeResponse.class);

            requireUsable(response == null ? null : response.status());
            if (response == null || response.results() == null || response.results().isEmpty()) {
                throw new NotFoundException("No address at that point.");
            }

            // Google orders reverse results most specific first, so the first is the street
            // address rather than the city that contains it.
            GoogleGeocodeResult best = response.results().get(0);
            return new GeoLocation(latitude, longitude, best.formattedAddress());
        } catch (RestClientException ex) {
            throw new ProviderUnavailableException("Google Maps reverse geocoding failed", ex);
        }
    }

    private List<GeoLocation> geocodeAll(String query, int limit) {
        if (query == null || query.isBlank()) {
            throw new ValidationException("Location query must not be blank");
        }
        if (!isConfigured()) {
            throw new ProviderUnavailableException("Google Maps API key is not configured");
        }
        requireBudget();

        RestClient client = restClient();
        String uri = String.format("%s?address=%s&key=%s",
                GEOCODE_PATH, encode(query), properties.getApiKey());

        try {
            GoogleGeocodeResponse response = client.get()
                    .uri(uri)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(GoogleGeocodeResponse.class);

            if (response == null || response.results() == null) {
                return List.of();
            }
            requireUsable(response.status());

            // Google ranks its own results, so taking the first N is taking its ranking rather
            // than imposing one.
            return response.results().stream()
                    .limit(Math.max(1, limit))
                    .map(result -> new GeoLocation(
                            result.geometry().location().lat(),
                            result.geometry().location().lng(),
                            result.formattedAddress()))
                    .toList();
        } catch (RestClientException ex) {
            throw new ProviderUnavailableException("Google Maps geocoding request failed", ex);
        }
    }

    @Override
    public RouteEstimate route(double pickupLat, double pickupLng, double destinationLat, double destinationLng) {
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new ProviderUnavailableException("Google Maps API key is not configured");
        }
        requireBudget();

        RestClient client = restClient();
        // departure_time=now is what makes Google return duration_in_traffic. Without it the
        // answer is a free-flow road, which is the same number at 4am and at 6pm.
        String uri = String.format(
                "%s?origins=%s,%s&destinations=%s,%s&departure_time=now&key=%s",
                DISTANCE_MATRIX_PATH,
                pickupLat,
                pickupLng,
                destinationLat,
                destinationLng,
                apiKey);

        try {
            GoogleDistanceMatrixResponse response = client.get()
                    .uri(uri)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(GoogleDistanceMatrixResponse.class);

            requireUsable(response == null ? null : response.status());
            if (response == null || response.rows() == null || response.rows().isEmpty()) {
                throw new ProviderUnavailableException("No route estimate returned from Google Maps");
            }

            GoogleDistanceRow row = response.rows().get(0);
            if (row.elements() == null || row.elements().isEmpty()) {
                throw new ProviderUnavailableException("No route elements returned from Google Maps");
            }

            GoogleDistanceElement element = row.elements().get(0);
            return new RouteEstimate(
                    element.distance().value(),
                    element.duration().value(),
                    element.distance().text(),
                    element.duration().text(),
                    element.durationInTraffic() == null ? null : element.durationInTraffic().value());
        } catch (RestClientException ex) {
            throw new ProviderUnavailableException("Google Maps route request failed", ex);
        }
    }

    /**
     * Stops before the call when today's budget is spent.
     *
     * <p>Thrown as unavailable rather than as a hard error: the caller falls through to the free
     * provider, so the platform keeps answering and only the bill stops.
     */
    private void requireBudget() {
        if (!dailyCallBudget.tryConsume("google-maps", properties.getDailyCallLimit())) {
            throw new ProviderUnavailableException("Google Maps daily call budget is spent");
        }
    }

    /**
     * Turns a quota or key problem into an availability failure, so the caller falls through.
     *
     * <p>Google answers 200 OK with a status field for these, which is exactly the shape that gets
     * mistaken for an empty result - and a quota that ran out would silently look like "no such
     * place" rather than "ask somebody else".
     */
    private static void requireUsable(String status) {
        if (status == null) {
            return;
        }
        switch (status) {
            case "OVER_QUERY_LIMIT", "OVER_DAILY_LIMIT" ->
                throw new ProviderUnavailableException("Google Maps quota is exhausted");
            case "REQUEST_DENIED" ->
                throw new ProviderUnavailableException("Google Maps rejected the key");
            default -> {
                // OK and ZERO_RESULTS both mean Google answered; the caller reads the payload.
            }
        }
    }

    private RestClient restClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(5000);

        return RestClient.builder()
                .requestFactory(factory)
                .baseUrl(properties.getBaseUrl())
                .defaultHeader(HttpHeaders.USER_AGENT, "RideX/1.0")
                .build();
    }

    private String encode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private record GoogleGeocodeResponse(String status, List<GoogleGeocodeResult> results) {}

    /**
     * Google names it formatted_address.
     *
     * <p>Mapped explicitly because nothing else in this codebase talks snake_case, so there is no
     * global naming strategy to lean on - and without this the field silently arrives null, which
     * looks like a place with no address rather than a mapping mistake.
     */
    private record GoogleGeocodeResult(
            @com.fasterxml.jackson.annotation.JsonProperty("formatted_address") String formattedAddress,
            GoogleGeometry geometry) {}

    private record GoogleGeometry(GoogleLocation location) {}

    private record GoogleLocation(double lat, double lng) {}

    private record GoogleDistanceMatrixResponse(String status, List<GoogleDistanceRow> rows) {}

    private record GoogleDistanceRow(List<GoogleDistanceElement> elements) {}

    private record GoogleDistanceElement(
            GoogleDistance distance,
            GoogleDuration duration,
            @com.fasterxml.jackson.annotation.JsonProperty("duration_in_traffic")
            GoogleDuration durationInTraffic) {}

    private record GoogleDistance(String text, double value) {}

    private record GoogleDuration(String text, long value) {}
}
