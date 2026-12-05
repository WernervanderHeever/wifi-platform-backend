package za.co.taxiwifi.device;

import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.Hashing;
import za.co.taxiwifi.common.security.RouterPrincipal;

/** Router registration, heartbeats and remote commands. */
@RestController
@RequestMapping("/api/devices")
public class DeviceController {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final MqttPublisher mqtt;
    private final ObjectMapper json;

    public DeviceController(JdbcClient jdbc, MqttPublisher mqtt, ObjectMapper json) {
        this.jdbc = jdbc;
        this.mqtt = mqtt;
        this.json = json;
    }

    // ------------------------------------------------------------------ admin

    public record RegisterRouterRequest(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{4,64}") String serial,
            @Size(max = 16) String vehicleReg,
            @Pattern(regexp = "taxi|bus|train") String vehicleType,
            UUID routeId) {}

    public record RouterView(UUID id, String serial, String vehicleReg, String vehicleType, UUID routeId, String status) {}

    public record RegisterRouterResponse(RouterView router, String deviceKey, String note) {}

    /** The device key is returned ONCE; only its hash is stored. */
    @PostMapping("/routers")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    public RegisterRouterResponse register(@Valid @RequestBody RegisterRouterRequest req) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String deviceKey = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        try {
            RouterView router = jdbc.sql("""
                    INSERT INTO routers (serial, api_key_hash, vehicle_reg, vehicle_type, route_id)
                    VALUES (:serial, :hash, :reg, :type, :route)
                    RETURNING id, serial, vehicle_reg, vehicle_type, route_id, status
                    """)
                    .param("serial", req.serial())
                    .param("hash", Hashing.sha256Hex(deviceKey))
                    .param("reg", req.vehicleReg())
                    .param("type", req.vehicleType() == null ? "taxi" : req.vehicleType())
                    .param("route", req.routeId())
                    .query(RouterView.class)
                    .single();
            return new RegisterRouterResponse(router, deviceKey,
                    "Store deviceKey on the router now. It cannot be retrieved again.");
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("conflict", "A router with this serial already exists");
        } catch (DataIntegrityViolationException e) {
            throw ApiException.notFound("Route not found");
        }
    }

    public record RouterListItem(UUID id, String serial, String vehicleReg, String vehicleType, UUID routeId,
                                 String firmwareVersion, String status, OffsetDateTime lastSeenAt, Double lastLat,
                                 Double lastLng, boolean wifiAvailable, int connectedUsers, boolean online) {}

    @GetMapping("/routers")
    @PreAuthorize("hasAnyRole('ADMIN', 'OPERATOR')")
    public Map<String, List<RouterListItem>> list() {
        var routers = jdbc.sql("""
                SELECT id, serial, vehicle_reg, vehicle_type, route_id, firmware_version, status,
                       last_seen_at, last_lat, last_lng, wifi_available, connected_users,
                       COALESCE(last_seen_at > now() - interval '5 minutes', false) AS online
                FROM routers ORDER BY serial
                """).query(RouterListItem.class).list();
        return Map.of("routers", routers);
    }

    public record UpdateRouterRequest(
            @Pattern(regexp = "active|maintenance|disabled") String status,
            @Size(max = 16) String vehicleReg,
            UUID routeId) {}

    @PatchMapping("/routers/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public RouterView update(@PathVariable UUID id, @Valid @RequestBody UpdateRouterRequest req) {
        return jdbc.sql("""
                UPDATE routers SET
                  status = COALESCE(:status, status),
                  vehicle_reg = COALESCE(:reg, vehicle_reg),
                  route_id = COALESCE(:route, route_id)
                WHERE id = :id
                RETURNING id, serial, vehicle_reg, vehicle_type, route_id, status
                """)
                .param("id", id)
                .param("status", req.status())
                .param("reg", req.vehicleReg())
                .param("route", req.routeId())
                .query(RouterView.class)
                .optional()
                .orElseThrow(() -> ApiException.notFound("Router not found"));
    }

    public record CommandRequest(
            @NotBlank @Pattern(regexp = "reboot|sync_ads|update_firmware|refresh_config") String command,
            Map<String, Object> payload) {}

    public record CommandView(UUID id, String command, JsonNode payload, String status, OffsetDateTime createdAt) {}

    record CommandRow(UUID id, String command, String payload, String status, OffsetDateTime createdAt) {}

    private CommandView toView(CommandRow r) {
        try {
            return new CommandView(r.id(), r.command(), json.readTree(r.payload()), r.status(), r.createdAt());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @PostMapping("/routers/{id}/commands")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    public CommandView queueCommand(@PathVariable UUID id, @Valid @RequestBody CommandRequest req)
            throws JsonProcessingException {
        String serial = jdbc.sql("SELECT serial FROM routers WHERE id = :id").param("id", id)
                .query(String.class).optional()
                .orElseThrow(() -> ApiException.notFound("Router not found"));

        CommandRow row = jdbc.sql("""
                INSERT INTO device_commands (router_id, command, payload)
                VALUES (:id, :command, CAST(:payload AS jsonb))
                RETURNING id, command, payload::text AS payload, status, created_at
                """)
                .param("id", id)
                .param("command", req.command())
                .param("payload", json.writeValueAsString(req.payload() == null ? Map.of() : req.payload()))
                .query(CommandRow.class)
                .single();

        CommandView view = toView(row);
        if (mqtt.publish("routers/" + serial + "/commands", json.writeValueAsString(view))) {
            jdbc.sql("UPDATE device_commands SET status = 'sent' WHERE id = :id").param("id", row.id()).update();
            view = new CommandView(view.id(), view.command(), view.payload(), "sent", view.createdAt());
        }
        return view;
    }

    // ------------------------------------------------------------------ router-facing

    public record HeartbeatRequest(
            @Size(max = 32) String firmwareVersion,
            @Min(0) @Max(100) Double cpuPct,
            @Min(0) @Max(100) Double memPct,
            @Min(0) @Max(100) Double storagePct,
            @Min(-150) @Max(0) Integer signalDbm,
            @Min(0) @Max(500) Integer connectedUsers,
            Boolean wifiAvailable) {}

    @PostMapping("/heartbeat")
    @PreAuthorize("hasRole('DEVICE')")
    @Transactional
    public Map<String, Object> heartbeat(@AuthenticationPrincipal RouterPrincipal router,
                                         @Valid @RequestBody HeartbeatRequest req) {
        int users = req.connectedUsers() == null ? 0 : req.connectedUsers();
        jdbc.sql("""
                INSERT INTO router_heartbeats (router_id, cpu_pct, mem_pct, storage_pct, signal_dbm, connected_users)
                VALUES (:id, :cpu, :mem, :storage, :signal, :users)
                """)
                .param("id", router.id()).param("cpu", req.cpuPct()).param("mem", req.memPct())
                .param("storage", req.storagePct()).param("signal", req.signalDbm()).param("users", users)
                .update();
        jdbc.sql("""
                UPDATE routers SET last_seen_at = now(), connected_users = :users, wifi_available = :wifi,
                       firmware_version = COALESCE(:fw, firmware_version)
                WHERE id = :id
                """)
                .param("id", router.id()).param("users", users)
                .param("wifi", req.wifiAvailable() == null || req.wifiAvailable())
                .param("fw", req.firmwareVersion())
                .update();
        Integer pending = jdbc.sql("""
                SELECT count(*) FROM device_commands WHERE router_id = :id AND status IN ('pending', 'sent')
                """).param("id", router.id()).query(Integer.class).single();
        return Map.of("ok", true, "pendingCommands", pending);
    }

    /** Fallback when MQTT is unavailable: the router polls for its commands. */
    @GetMapping("/commands")
    @PreAuthorize("hasRole('DEVICE')")
    public Map<String, List<CommandView>> pollCommands(@AuthenticationPrincipal RouterPrincipal router) {
        var rows = jdbc.sql("""
                UPDATE device_commands SET status = 'sent'
                WHERE router_id = :id AND status IN ('pending', 'sent')
                RETURNING id, command, payload::text AS payload, status, created_at
                """).param("id", router.id()).query(CommandRow.class).list();
        return Map.of("commands", rows.stream().map(this::toView).toList());
    }

    public record AckRequest(Boolean success) {}

    @PostMapping("/commands/{id}/ack")
    @PreAuthorize("hasRole('DEVICE')")
    public Map<String, Object> ack(@AuthenticationPrincipal RouterPrincipal router, @PathVariable UUID id,
                                   @RequestBody(required = false) AckRequest req) {
        boolean success = req == null || req.success() == null || req.success();
        // Scoped to router_id so one router can't ack another router's commands.
        int updated = jdbc.sql("""
                UPDATE device_commands SET status = :status, acked_at = now()
                WHERE id = :id AND router_id = :router AND status IN ('pending', 'sent')
                """)
                .param("status", success ? "acked" : "failed")
                .param("id", id).param("router", router.id())
                .update();
        if (updated == 0) {
            throw ApiException.notFound("Command not found");
        }
        return Map.of("ok", true);
    }
}
