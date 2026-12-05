package za.co.taxiwifi.ads;

import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.AppProperties;

/**
 * Ad selection and view verification.
 *
 * Anti-bypass: the backend records when a view STARTS and refuses to mark it complete until
 * the ad's full duration has elapsed on the server clock. Only a completed view opens a WiFi
 * session, so skipping the video on the phone gets nothing.
 */
@Service
public class AdService {

    private static final int COMPLETE_TOLERANCE_SEC = 1; // network latency allowance
    private static final int VIEW_EXPIRY_MIN = 10;        // unfinished views older than this are void
    private static final int REPEAT_WINDOW_MIN = 60;      // avoid repeating an ad to the same device within the hour

    static final String ELIGIBLE_ADS_SQL = """
            SELECT a.id, a.title, a.media_url, a.media_sha256, a.duration_sec, c.cpv_cents
            FROM ads a JOIN campaigns c ON c.id = a.campaign_id
            WHERE a.status = 'active' AND c.status = 'active'
              AND c.starts_at <= now() AND (c.ends_at IS NULL OR c.ends_at > now())
              AND c.spent_cents + c.cpv_cents <= c.budget_cents
            """;

    private final JdbcClient jdbc;
    private final AppProperties.Session sessionCfg;

    public AdService(JdbcClient jdbc, AppProperties props) {
        this.jdbc = jdbc;
        this.sessionCfg = props.session();
    }

    public record EligibleAd(UUID id, String title, String mediaUrl, String mediaSha256, int durationSec, int cpvCents) {}

    public record StartedView(UUID viewId, OffsetDateTime startedAt, EligibleAd ad) {}

    record ViewRow(UUID id, OffsetDateTime startedAt) {}

    public StartedView startView(UUID routerId, String deviceMac, UUID userId) {
        // Prefer ads this device hasn't seen recently; then weighted-random by what the advertiser pays
        // (-ln(U)/w picks each ad with probability proportional to w).
        EligibleAd ad = jdbc.sql("WITH eligible AS (" + ELIGIBLE_ADS_SQL + """
                ), recent AS (
                  SELECT DISTINCT ad_id FROM ad_views
                  WHERE router_id = :router AND device_mac = :mac AND started_at > :since)
                SELECT e.* FROM eligible e
                ORDER BY (e.id IN (SELECT ad_id FROM recent)), -ln(random()) / e.cpv_cents
                LIMIT 1
                """)
                .param("router", routerId)
                .param("mac", deviceMac)
                .param("since", OffsetDateTime.now().minusMinutes(REPEAT_WINDOW_MIN))
                .query(EligibleAd.class)
                .optional()
                .orElseThrow(() -> ApiException.notFound("no_ads", "No ads available right now"));

        ViewRow view = jdbc.sql("""
                INSERT INTO ad_views (ad_id, router_id, user_id, device_mac) VALUES (:ad, :router, :user, :mac)
                RETURNING id, started_at
                """)
                .param("ad", ad.id()).param("router", routerId).param("user", userId).param("mac", deviceMac)
                .query(ViewRow.class).single();
        return new StartedView(view.id(), view.startedAt(), ad);
    }

    record ViewForUpdate(UUID id, UUID userId, String deviceMac, String status, int durationSec, UUID campaignId,
                         double elapsedSec) {}

    public record GrantedSession(UUID id, String deviceMac, long quotaBytes, OffsetDateTime expiresAt) {}

    /** Marks a view complete, charges the advertiser and opens a WiFi session, all in one transaction. */
    @Transactional(noRollbackFor = ViewExpiredException.class)
    public GrantedSession completeView(UUID viewId, UUID routerId) {
        // FOR UPDATE stops the same view being completed twice in parallel.
        ViewForUpdate view = jdbc.sql("""
                SELECT v.id, v.user_id, v.device_mac, v.status, a.duration_sec, a.campaign_id,
                       EXTRACT(EPOCH FROM (now() - v.started_at))::float8 AS elapsed_sec
                FROM ad_views v JOIN ads a ON a.id = v.ad_id
                WHERE v.id = :id AND v.router_id = :router
                FOR UPDATE OF v
                """)
                .param("id", viewId).param("router", routerId)
                .query(ViewForUpdate.class)
                .optional()
                .orElseThrow(() -> ApiException.notFound("View not found"));

        if (!"started".equals(view.status())) {
            throw ApiException.conflict("view_closed", "View already " + view.status());
        }
        if (view.elapsedSec() > VIEW_EXPIRY_MIN * 60) {
            jdbc.sql("UPDATE ad_views SET status = 'rejected' WHERE id = :id").param("id", view.id()).update();
            throw new ViewExpiredException();
        }
        if (view.elapsedSec() + COMPLETE_TOLERANCE_SEC < view.durationSec()) {
            // Too early: leave the view open so the user can still finish watching.
            long remaining = (long) Math.ceil(view.durationSec() - view.elapsedSec());
            throw ApiException.badRequest("ad_not_finished", "Ad not finished. " + remaining + "s remaining.");
        }

        // Charges only if budget remains; the WHERE clause makes overspending impossible under concurrency.
        Integer charged = jdbc.sql("""
                UPDATE campaigns SET spent_cents = spent_cents + cpv_cents
                WHERE id = :id AND spent_cents + cpv_cents <= budget_cents
                RETURNING cpv_cents
                """)
                .param("id", view.campaignId())
                .query(Integer.class).optional().orElse(0);

        jdbc.sql("""
                UPDATE ad_views SET status = 'completed', completed_at = now(), watched_sec = :watched, charged_cents = :charged
                WHERE id = :id
                """)
                .param("id", view.id()).param("watched", (int) view.elapsedSec()).param("charged", charged)
                .update();

        // One active session per device per router: close the old one, open a new one.
        jdbc.sql("""
                UPDATE wifi_sessions SET status = 'ended', ended_at = now()
                WHERE router_id = :router AND device_mac = :mac AND status = 'active'
                """)
                .param("router", routerId).param("mac", view.deviceMac()).update();

        return jdbc.sql("""
                INSERT INTO wifi_sessions (router_id, user_id, device_mac, ad_view_id, quota_bytes, expires_at)
                VALUES (:router, :user, :mac, :view, :quota, :expires)
                RETURNING id, device_mac, quota_bytes, expires_at
                """)
                .param("router", routerId)
                .param("user", view.userId())
                .param("mac", view.deviceMac())
                .param("view", view.id())
                .param("quota", (long) sessionCfg.freeQuotaMb() * 1024 * 1024)
                .param("expires", OffsetDateTime.now().plusMinutes(sessionCfg.freeMinutes()))
                .query(GrantedSession.class).single();
    }

    /** Separate type so the 'rejected' status update is committed rather than rolled back. */
    public static class ViewExpiredException extends ApiException {
        public ViewExpiredException() {
            super(org.springframework.http.HttpStatus.BAD_REQUEST, "view_expired", "View expired. Start a new one.");
        }
    }
}
