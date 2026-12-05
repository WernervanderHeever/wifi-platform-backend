package za.co.taxiwifi.billing;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.Hashing;
import za.co.taxiwifi.common.security.CurrentUser;

@RestController
@RequestMapping("/api/billing")
public class BillingController {

    private static final Logger log = LoggerFactory.getLogger(BillingController.class);

    private final BillingService billing;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public BillingController(BillingService billing, JdbcClient jdbc, ObjectMapper json) {
        this.billing = billing;
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping("/bundles")
    public Map<String, Object> bundles() {
        return Map.of("currency", "ZAR", "bundles", List.copyOf(BillingService.BUNDLES.values()));
    }

    /** Paystack requires an email for the receipt. */
    public record PurchaseRequest(@NotBlank String bundleId, @NotBlank @Email String email) {}

    @PostMapping("/bundles/purchase")
    @ResponseStatus(HttpStatus.CREATED)
    public BillingService.PurchaseResult purchase(@AuthenticationPrincipal Jwt jwt,
                                                  @Valid @RequestBody PurchaseRequest req) throws JsonProcessingException {
        return billing.purchase(CurrentUser.id(jwt), req.bundleId(), req.email());
    }

    /**
     * Paystack webhook. The body is read as raw bytes because the HMAC-SHA512 signature
     * covers the exact bytes Paystack sent; re-serialised JSON would not match.
     */
    @PostMapping("/webhooks/paystack")
    public ResponseEntity<Void> paystackWebhook(
            @RequestHeader(value = "x-paystack-signature", required = false) String signature,
            @RequestBody byte[] rawBody) throws Exception {
        if (!billing.paystackConfigured() || signature == null
                || !Hashing.constantTimeEquals(Hashing.hmacSha512Hex(billing.paystackSecret(), rawBody), signature)) {
            throw ApiException.unauthorized("bad_signature", "Bad signature");
        }
        JsonNode event = json.readTree(rawBody);
        JsonNode data = event.path("data");
        if ("charge.success".equals(event.path("event").asText()) && data.hasNonNull("reference")) {
            String result = billing.settle(data.path("reference").asText(), data.path("amount").asLong(-1),
                    data.path("currency").asText(null));
            log.info("Paystack charge.success {} -> {}", data.path("reference").asText(), result);
        }
        // Always 200 for a valid signature so Paystack stops retrying.
        return ResponseEntity.ok().build();
    }

    @GetMapping("/me/balance")
    public Map<String, Long> balance(@AuthenticationPrincipal Jwt jwt) {
        Long bytes = jdbc.sql("SELECT bytes_balance FROM user_data_credits WHERE user_id = :u")
                .param("u", CurrentUser.id(jwt)).query(Long.class).optional().orElse(0L);
        return Map.of("bytesBalance", bytes);
    }

    public record Transaction(String reference, String kind, long amountCents, String currency, String status,
                              OffsetDateTime createdAt, OffsetDateTime settledAt) {}

    @GetMapping("/me/transactions")
    public Map<String, List<Transaction>> transactions(@AuthenticationPrincipal Jwt jwt) {
        var list = jdbc.sql("""
                SELECT reference, kind, amount_cents, currency, status, created_at, settled_at
                FROM transactions WHERE user_id = :u ORDER BY created_at DESC LIMIT 50
                """).param("u", CurrentUser.id(jwt)).query(Transaction.class).list();
        return Map.of("transactions", list);
    }
}
