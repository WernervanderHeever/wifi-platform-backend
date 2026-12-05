package za.co.taxiwifi.geo;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import za.co.taxiwifi.common.security.RouterPrincipal;

@RestController
@RequestMapping("/api/geo")
@Validated
public class GeoController {

    private final GeoService geo;

    public GeoController(GeoService geo) {
        this.geo = geo;
    }

    public record PointRequest(
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng,
            @DecimalMin("0") @DecimalMax("250") Double speedKmh,
            @DecimalMin("0") @DecimalMax("360") Double heading,
            @NotNull Instant recordedAt) {}

    public record LocationBatch(@NotEmpty @Size(max = 500) List<@Valid PointRequest> points) {}

    /** Routers send batches so points buffered while offline aren't lost. */
    @PostMapping("/locations")
    @PreAuthorize("hasRole('DEVICE')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Integer> locations(@AuthenticationPrincipal RouterPrincipal router,
                                          @Valid @RequestBody LocationBatch batch) {
        var points = batch.points().stream()
                .map(p -> new GeoService.LocationPoint(p.lat(), p.lng(), p.speedKmh(), p.heading(), p.recordedAt()))
                .toList();
        return Map.of("accepted", geo.ingest(router.id(), points));
    }

    /** Public: returns vehicle positions only, no personal data. */
    @GetMapping("/vehicles/nearby")
    public Map<String, List<GeoService.NearbyVehicle>> nearby(
            @RequestParam @DecimalMin("-90") @DecimalMax("90") double lat,
            @RequestParam @DecimalMin("-180") @DecimalMax("180") double lng,
            @RequestParam(defaultValue = "3") @DecimalMin("0.1") @DecimalMax("20") double radiusKm,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return Map.of("vehicles", geo.nearby(lat, lng, radiusKm, limit));
    }

    @GetMapping("/vehicles/{id}/track")
    public Map<String, List<GeoService.TrackPoint>> track(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "30") @Min(1) @Max(120) int minutes) {
        return Map.of("points", geo.track(id, minutes));
    }
}
