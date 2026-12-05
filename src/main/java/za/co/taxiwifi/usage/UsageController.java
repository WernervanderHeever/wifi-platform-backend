package za.co.taxiwifi.usage;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import za.co.taxiwifi.common.security.CurrentUser;
import za.co.taxiwifi.common.security.RouterPrincipal;

/**
 * Data tracking: routers report per-session byte counters; quotas are enforced here and the
 * response tells the router which devices to cut off.
 */
@RestController
@RequestMapping("/api/data")
public class UsageController {

    private static final Logger log = LoggerFactory.getLogger(UsageController.class);

    private final JdbcClient jdbc;

    public UsageController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record UsageReport(@NotNull UUID sessionId, @NotNull @Min(0) Long bytesUp, @NotNull @Min(0) Long bytesDown) {}

    public record UsageBatch(@NotEmpty @Size(max = 200) List<@Valid UsageReport> reports) {}

    public record UsageResult(UUID sessionId, String deviceMac, boolean allow, String status, Long remainingBytes) {}

    record SessionRow(UUID id, String deviceMac, String status, long quotaBytes, long usedBytes) {}

    /**
     * Counters are CUMULATIVE totals for the session (not deltas), so a retried report can't
     * double-count, and GREATEST() ignores stale reports that arrive out of order.
     */
    @PostMapping("/usage")
    @PreAuthorize("hasRole('DEVICE')")
    public Map<String, List<UsageResult>> report(@AuthenticationPrincipal RouterPrincipal router,
                                                 @Valid @RequestBody UsageBatch batch) {
        List<UsageResult> results = new ArrayList<>();
        for (UsageReport r : batch.reports()) {
            // router_id in the WHERE: a router can only report on its own sessions.
            var row = jdbc.sql("""
                    UPDATE wifi_sessions SET
                      bytes_up = GREATEST(bytes_up, :up),
                      bytes_down = GREATEST(bytes_down, :down),
                      status = CASE
                        WHEN status <> 'active' THEN status
                        WHEN GREATEST(bytes_up, :up) + GREATEST(bytes_down, :down) >= quota_bytes THEN 'exhausted'
                        WHEN expires_at <= now() THEN 'expired'
                        ELSE 'active' END,
                      ended_at = CASE
                        WHEN status = 'active' AND (GREATEST(bytes_up, :up) + GREATEST(bytes_down, :down) >= quota_bytes
                                                    OR expires_at <= now()) THEN now()
                        ELSE ended_at END
                    WHERE id = :id AND router_id = :router
                    RETURNING id, device_mac, status, quota_bytes, bytes_up + bytes_down AS used_bytes
                    """)
                    .param("up", r.bytesUp())
                    .param("down", r.bytesDown())
                    .param("id", r.sessionId())
                    .param("router", router.id())
                    .query(SessionRow.class)
                    .optional();
            results.add(row
                    .map(s -> new UsageResult(s.id(), s.deviceMac(), "active".equals(s.status()), s.status(),
                            Math.max(0, s.quotaBytes() - s.usedBytes())))
                    .orElse(new UsageResult(r.sessionId(), null, false, "unknown", null)));
        }
        return Map.of("results", results);
    }

    public record ActiveSession(UUID id, String deviceMac, long quotaBytes, long usedBytes, OffsetDateTime expiresAt) {}

    /** The router syncs its firewall allow-list from this. */
    @GetMapping("/sessions/active")
    @PreAuthorize("hasRole('DEVICE')")
    public Map<String, List<ActiveSession>> active(@AuthenticationPrincipal RouterPrincipal router) {
        var list = jdbc.sql("""
                SELECT id, device_mac, quota_bytes, bytes_up + bytes_down AS used_bytes, expires_at
                FROM wifi_sessions WHERE router_id = :router AND status = 'active' AND expires_at > now()
                """).param("router", router.id()).query(ActiveSession.class).list();
        return Map.of("sessions", list);
    }

    public record MySession(UUID id, UUID routerId, String status, long quotaBytes, long bytesUp, long bytesDown,
                            OffsetDateTime startedAt, OffsetDateTime expiresAt, OffsetDateTime endedAt) {}

    @GetMapping("/me/sessions")
    public Map<String, List<MySession>> mine(@AuthenticationPrincipal Jwt jwt) {
        var list = jdbc.sql("""
                SELECT id, router_id, status, quota_bytes, bytes_up, bytes_down, started_at, expires_at, ended_at
                FROM wifi_sessions WHERE user_id = :u ORDER BY started_at DESC LIMIT 50
                """).param("u", CurrentUser.id(jwt)).query(MySession.class).list();
        return Map.of("sessions", list);
    }

    @Scheduled(fixedDelayString = "${taxiwifi.session.sweep-interval:PT1M}")
    public void expireSessions() {
        int n = jdbc.sql("""
                UPDATE wifi_sessions SET status = 'expired', ended_at = now()
                WHERE status = 'active' AND expires_at <= now()
                """).update();
        if (n > 0) {
            log.info("Expired {} WiFi sessions", n);
        }
    }
}
