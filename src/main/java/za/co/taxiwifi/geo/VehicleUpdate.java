package za.co.taxiwifi.geo;

import java.time.Instant;
import java.util.UUID;

/** Pushed to WebSocket subscribers whenever a vehicle reports a new position. */
public record VehicleUpdate(UUID id, double lat, double lng, Double speedKmh, Double heading, String vehicleType,
                            String vehicleReg, boolean wifiAvailable, int connectedUsers, Instant at) {}
