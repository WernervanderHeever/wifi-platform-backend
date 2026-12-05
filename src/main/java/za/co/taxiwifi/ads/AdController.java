package za.co.taxiwifi.ads;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.security.CurrentUser;
import za.co.taxiwifi.common.security.RouterPrincipal;

@RestController
@RequestMapping("/api/ads")
public class AdController {

    private static final String MAC_REGEX = "(?i)^([0-9a-f]{2}:){5}[0-9a-f]{2}$";

    private final JdbcClient jdbc;
    private final AdService ads;

    public AdController(JdbcClient jdbc, AdService ads) {
        this.jdbc = jdbc;
        this.ads = ads;
    }

    // ------------------------------------------------------------------ campaign management

    public record Campaign(UUID id, UUID advertiserId, String name, String status, long budgetCents,
                           long spentCents, int cpvCents, OffsetDateTime startsAt, OffsetDateTime endsAt,
                           OffsetDateTime createdAt) {}

    public record CreateCampaignRequest(
            @NotBlank @Size(min = 2, max = 128) String name,
            @NotNull @Min(100) Long budgetCents,
            @NotNull @Min(1) Integer cpvCents,
            Instant startsAt,
            Instant endsAt) {}

    @PostMapping("/campaigns")
    @PreAuthorize("hasAnyRole('ADMIN', 'ADVERTISER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Campaign createCampaign(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateCampaignRequest req) {
        Instant starts = req.startsAt() == null ? Instant.now() : req.startsAt();
        if (req.endsAt() != null && !req.endsAt().isAfter(starts)) {
            throw ApiException.badRequest("validation_error", "endsAt must be after startsAt");
        }
        return jdbc.sql("""
                INSERT INTO campaigns (advertiser_id, name, budget_cents, cpv_cents, starts_at, ends_at)
                VALUES (:adv, :name, :budget, :cpv, :starts, :ends)
                RETURNING *
                """)
                .param("adv", CurrentUser.id(jwt))
                .param("name", req.name())
                .param("budget", req.budgetCents())
                .param("cpv", req.cpvCents())
                .param("starts", OffsetDateTime.ofInstant(starts, ZoneOffset.UTC))
                .param("ends", req.endsAt() == null ? null : OffsetDateTime.ofInstant(req.endsAt(), ZoneOffset.UTC))
                .query(Campaign.class).single();
    }

    @GetMapping("/campaigns")
    @PreAuthorize("hasAnyRole('ADMIN', 'ADVERTISER')")
    public Map<String, List<Campaign>> listCampaigns(@AuthenticationPrincipal Jwt jwt) {
        var list = CurrentUser.isAdmin(jwt)
                ? jdbc.sql("SELECT * FROM campaigns ORDER BY created_at DESC").query(Campaign.class).list()
                : jdbc.sql("SELECT * FROM campaigns WHERE advertiser_id = :u ORDER BY created_at DESC")
                    .param("u", CurrentUser.id(jwt)).query(Campaign.class).list();
        return Map.of("campaigns", list);
    }

    private Campaign loadOwnedCampaign(UUID id, Jwt jwt) {
        Campaign c = jdbc.sql("SELECT * FROM campaigns WHERE id = :id").param("id", id)
                .query(Campaign.class).optional()
                .orElseThrow(() -> ApiException.notFound("Campaign not found"));
        if (!CurrentUser.isAdmin(jwt) && !CurrentUser.id(jwt).equals(c.advertiserId())) {
            throw ApiException.forbidden();
        }
        return c;
    }

    public record CampaignStatusRequest(@NotBlank @Pattern(regexp = "active|paused|ended") String status) {}

    @PatchMapping("/campaigns/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'ADVERTISER')")
    public Campaign updateCampaign(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                   @Valid @RequestBody CampaignStatusRequest req) {
        loadOwnedCampaign(id, jwt);
        return jdbc.sql("UPDATE campaigns SET status = :s WHERE id = :id RETURNING *")
                .param("s", req.status()).param("id", id)
                .query(Campaign.class).single();
    }

    public record Ad(UUID id, UUID campaignId, String title, String mediaUrl, String mediaSha256, int durationSec,
                     String status, OffsetDateTime createdAt) {}

    public record CreateAdRequest(
            @NotBlank @Size(max = 128) String title,
            @NotBlank @Pattern(regexp = "https?://\\S+") String mediaUrl,
            @Pattern(regexp = "[0-9a-fA-F]{64}") String mediaSha256,
            @NotNull @Min(5) @Max(120) Integer durationSec) {}

    @PostMapping("/campaigns/{id}/ads")
    @PreAuthorize("hasAnyRole('ADMIN', 'ADVERTISER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Ad createAd(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody CreateAdRequest req) {
        loadOwnedCampaign(id, jwt);
        return jdbc.sql("""
                INSERT INTO ads (campaign_id, title, media_url, media_sha256, duration_sec)
                VALUES (:c, :title, :url, :sha, :dur)
                RETURNING *
                """)
                .param("c", id).param("title", req.title()).param("url", req.mediaUrl())
                .param("sha", req.mediaSha256() == null ? null : req.mediaSha256().toLowerCase())
                .param("dur", req.durationSec())
                .query(Ad.class).single();
    }

    // ------------------------------------------------------------------ router-facing

    /** Everything the router should cache on its SD card for offline playback. */
    @GetMapping("/manifest")
    @PreAuthorize("hasRole('DEVICE')")
    public Map<String, Object> manifest() {
        var list = jdbc.sql(AdService.ELIGIBLE_ADS_SQL + " ORDER BY a.created_at")
                .query(AdService.EligibleAd.class).list();
        return Map.of("generatedAt", Instant.now(), "ads", list);
    }

    public record StartViewRequest(@NotBlank @Pattern(regexp = MAC_REGEX) String deviceMac, UUID userId) {}

    @PostMapping("/views")
    @PreAuthorize("hasRole('DEVICE')")
    @ResponseStatus(HttpStatus.CREATED)
    public AdService.StartedView startView(@AuthenticationPrincipal RouterPrincipal router,
                                           @Valid @RequestBody StartViewRequest req) {
        return ads.startView(router.id(), req.deviceMac().toLowerCase(), req.userId());
    }

    @PostMapping("/views/{id}/complete")
    @PreAuthorize("hasRole('DEVICE')")
    public Map<String, Object> completeView(@AuthenticationPrincipal RouterPrincipal router, @PathVariable UUID id) {
        return Map.of("granted", true, "session", ads.completeView(id, router.id()));
    }
}
