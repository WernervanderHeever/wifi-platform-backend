package za.co.taxiwifi.analytics;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.security.CurrentUser;

/** Read-only reporting for admins, operators and advertisers. */
@RestController
@RequestMapping("/api/analytics")
@Validated
public class AnalyticsController {

    private final JdbcClient jdbc;

    public AnalyticsController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record ViewStats(int started, int completed, long revenueCents) {}

    record WifiStats(int sessions, int uniqueDevices, long bytesUsed) {}

    record RouterStats(int total, int online) {}

    public record AdViews(int started, int completed, double completionRate) {}

    public record Summary(int periodDays, AdViews adViews, long revenueCents, WifiStats wifi, RouterStats routers) {}

    @GetMapping("/summary")
    @PreAuthorize("hasAnyRole('ADMIN', 'OPERATOR')")
    public Summary summary(@RequestParam(defaultValue = "7") @Min(1) @Max(90) int days) {
        OffsetDateTime since = OffsetDateTime.now().minusDays(days);
        ViewStats v = jdbc.sql("""
                SELECT count(*)::int AS started,
                       (count(*) FILTER (WHERE status = 'completed'))::int AS completed,
                       COALESCE(sum(charged_cents), 0)::bigint AS revenue_cents
                FROM ad_views WHERE started_at > :since
                """).param("since", since).query(ViewStats.class).single();
        WifiStats w = jdbc.sql("""
                SELECT count(*)::int AS sessions, count(DISTINCT device_mac)::int AS unique_devices,
                       COALESCE(sum(bytes_up + bytes_down), 0)::bigint AS bytes_used
                FROM wifi_sessions WHERE started_at > :since
                """).param("since", since).query(WifiStats.class).single();
        RouterStats r = jdbc.sql("""
                SELECT count(*)::int AS total,
                       (count(*) FILTER (WHERE last_seen_at > now() - interval '5 minutes'))::int AS online
                FROM routers WHERE status <> 'disabled'
                """).query(RouterStats.class).single();

        double rate = v.started() == 0 ? 0 : Math.round(v.completed() * 1000.0 / v.started()) / 10.0;
        return new Summary(days, new AdViews(v.started(), v.completed(), rate), v.revenueCents(), w, r);
    }

    record CampaignRow(UUID id, UUID advertiserId, String name, long budgetCents, long spentCents, String status) {}

    public record DailyStats(OffsetDateTime day, int completedViews, int startedViews, long spentCents) {}

    @GetMapping("/campaigns/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'ADVERTISER')")
    public Map<String, Object> campaign(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                        @RequestParam(defaultValue = "7") @Min(1) @Max(90) int days) {
        CampaignRow c = jdbc.sql("""
                SELECT id, advertiser_id, name, budget_cents, spent_cents, status FROM campaigns WHERE id = :id
                """).param("id", id).query(CampaignRow.class).optional()
                .orElseThrow(() -> ApiException.notFound("Campaign not found"));
        if (!CurrentUser.isAdmin(jwt) && !CurrentUser.id(jwt).equals(c.advertiserId())) {
            throw ApiException.forbidden();
        }
        List<DailyStats> daily = jdbc.sql("""
                SELECT date_trunc('day', v.started_at) AS day,
                       (count(*) FILTER (WHERE v.status = 'completed'))::int AS completed_views,
                       count(*)::int AS started_views,
                       COALESCE(sum(v.charged_cents), 0)::bigint AS spent_cents
                FROM ad_views v JOIN ads a ON a.id = v.ad_id
                WHERE a.campaign_id = :id AND v.started_at > :since
                GROUP BY 1 ORDER BY 1
                """).param("id", id).param("since", OffsetDateTime.now().minusDays(days))
                .query(DailyStats.class).list();
        return Map.of(
                "campaign", Map.of("id", c.id(), "name", c.name(), "budgetCents", c.budgetCents(),
                        "spentCents", c.spentCents(), "status", c.status()),
                "daily", daily);
    }
}
