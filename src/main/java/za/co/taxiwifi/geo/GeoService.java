package za.co.taxiwifi.geo;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import za.co.taxiwifi.common.ApiException;

@Service
public class GeoService {

    static final String LIVE_KEY = "vehicles:live";
    static final String UPDATES_CHANNEL = "geo:vehicle-updates";
    private static final int STALE_AFTER_SEC = 300; // vehicles silent for 5 minutes are hidden
    private static final long MAX_CLOCK_DRIFT_SEC = 120;

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public GeoService(JdbcClient jdbc, StringRedisTemplate redis, ObjectMapper json) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.json = json;
    }

    public record LocationPoint(double lat, double lng, Double speedKmh, Double heading, Instant recordedAt) {}

    record VehicleRow(String vehicleType, String vehicleReg, boolean wifiAvailable, int connectedUsers) {}

    /** Points may arrive late and out of order (buffered while offline); only the newest moves the live marker. */
    @Transactional
    public int ingest(UUID routerId, List<LocationPoint> points) {
        Instant latestAllowed = Instant.now().plusSeconds(MAX_CLOCK_DRIFT_SEC);
        for (LocationPoint p : points) {
            if (p.recordedAt().isAfter(latestAllowed)) {
                throw ApiException.badRequest("validation_error", "recordedAt is in the future");
            }
        }
        List<LocationPoint> sorted = points.stream().sorted(Comparator.comparing(LocationPoint::recordedAt)).toList();

        for (LocationPoint p : sorted) {
            jdbc.sql("""
                    INSERT INTO router_locations (router_id, lat, lng, speed_kmh, heading, recorded_at)
                    VALUES (:router, :lat, :lng, :speed, :heading, :at)
                    """)
                    .param("router", routerId).param("lat", p.lat()).param("lng", p.lng())
                    .param("speed", p.speedKmh()).param("heading", p.heading())
                    .param("at", OffsetDateTime.ofInstant(p.recordedAt(), ZoneOffset.UTC))
                    .update();
        }

        LocationPoint latest = sorted.get(sorted.size() - 1);
        VehicleRow v = jdbc.sql("""
                UPDATE routers SET last_lat = :lat, last_lng = :lng, last_seen_at = now()
                WHERE id = :id
                RETURNING vehicle_type, vehicle_reg, wifi_available, connected_users
                """)
                .param("id", routerId).param("lat", latest.lat()).param("lng", latest.lng())
                .query(VehicleRow.class).single();

        redis.opsForGeo().add(LIVE_KEY, new Point(latest.lng(), latest.lat()), routerId.toString());
        var update = new VehicleUpdate(routerId, latest.lat(), latest.lng(), latest.speedKmh(), latest.heading(),
                v.vehicleType(), v.vehicleReg(), v.wifiAvailable(), v.connectedUsers(), latest.recordedAt());
        try {
            redis.convertAndSend(UPDATES_CHANNEL, json.writeValueAsString(update));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return sorted.size();
    }

    public record NearbyVehicle(UUID id, String vehicleType, String vehicleReg, Double lat, Double lng,
                                boolean wifiAvailable, int connectedUsers, OffsetDateTime lastSeenAt,
                                String routeName, double distanceKm) {}

    record VehicleDetails(UUID id, String vehicleType, String vehicleReg, Double lat, Double lng,
                                  boolean wifiAvailable, int connectedUsers, OffsetDateTime lastSeenAt,
                                  String routeName) {}

    public List<NearbyVehicle> nearby(double lat, double lng, double radiusKm, int limit) {
        var results = redis.opsForGeo().search(
                LIVE_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().sortAscending().limit(limit));
        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        Map<UUID, Double> distances = new HashMap<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : results.getContent()) {
            distances.put(UUID.fromString(r.getContent().getName()), r.getDistance().getValue());
        }

        // Postgres decides what's still live: active routers seen in the last 5 minutes.
        var details = jdbc.sql("""
                SELECT r.id, r.vehicle_type, r.vehicle_reg, r.last_lat AS lat, r.last_lng AS lng,
                       r.wifi_available, r.connected_users, r.last_seen_at, rt.name AS route_name
                FROM routers r LEFT JOIN routes rt ON rt.id = r.route_id
                WHERE r.id IN (:ids) AND r.status = 'active'
                  AND r.last_seen_at > :cutoff
                """)
                .param("ids", List.copyOf(distances.keySet()))
                .param("cutoff", OffsetDateTime.now().minusSeconds(STALE_AFTER_SEC))
                .query(VehicleDetails.class).list();

        List<NearbyVehicle> out = new ArrayList<>();
        for (VehicleDetails d : details) {
            double km = Math.round(distances.get(d.id()) * 100.0) / 100.0;
            out.add(new NearbyVehicle(d.id(), d.vehicleType(), d.vehicleReg(), d.lat(), d.lng(), d.wifiAvailable(),
                    d.connectedUsers(), d.lastSeenAt(), d.routeName(), km));
        }
        out.sort(Comparator.comparingDouble(NearbyVehicle::distanceKm));
        return out;
    }

    public record TrackPoint(double lat, double lng, Double speedKmh, Double heading, OffsetDateTime recordedAt) {}

    public List<TrackPoint> track(UUID routerId, int minutes) {
        return jdbc.sql("""
                SELECT lat, lng, speed_kmh, heading, recorded_at FROM router_locations
                WHERE router_id = :id AND recorded_at > :since
                ORDER BY recorded_at
                """)
                .param("id", routerId)
                .param("since", OffsetDateTime.now().minus(minutes, ChronoUnit.MINUTES))
                .query(TrackPoint.class).list();
    }

    /** Great-circle distance, used to filter WebSocket updates per subscriber. */
    static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.pow(Math.sin(dLng / 2), 2);
        return 6371 * 2 * Math.asin(Math.sqrt(a));
    }
}
