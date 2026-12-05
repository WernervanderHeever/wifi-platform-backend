package za.co.taxiwifi.billing;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.AppProperties;

/** Data bundles paid through Paystack (ZAR). Prices live here; clients only say which bundle. */
@Service
public class BillingService {

    private static final Logger log = LoggerFactory.getLogger(BillingService.class);
    private static final long MB = 1024L * 1024L;

    public record Bundle(String id, long bytes, long amountCents) {}

    public static final Map<String, Bundle> BUNDLES;
    static {
        Map<String, Bundle> m = new LinkedHashMap<>();
        m.put("100MB", new Bundle("100MB", 100 * MB, 500));     // R5
        m.put("500MB", new Bundle("500MB", 500 * MB, 2000));    // R20
        m.put("1GB", new Bundle("1GB", 1024 * MB, 3500));       // R35
        BUNDLES = Collections.unmodifiableMap(m);
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final AppProperties.Paystack paystack;
    private final boolean prod;
    private final RestClient http;

    public BillingService(JdbcClient jdbc, ObjectMapper json, AppProperties props, RestClient.Builder builder,
                          Environment env) {
        this.jdbc = jdbc;
        this.json = json;
        this.paystack = props.paystack();
        this.prod = env.matchesProfiles("prod");
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = builder.requestFactory(factory).build();
    }

    public boolean paystackConfigured() {
        return paystack.secretKey() != null && !paystack.secretKey().isBlank();
    }

    public String paystackSecret() {
        return paystack.secretKey();
    }

    public record PurchaseResult(String reference, String authorizationUrl, Boolean devMode) {}

    public PurchaseResult purchase(UUID userId, String bundleId, String email) throws JsonProcessingException {
        Bundle bundle = BUNDLES.get(bundleId);
        if (bundle == null) {
            throw ApiException.badRequest("validation_error", "Unknown bundleId");
        }
        String reference = "twf_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.sql("""
                INSERT INTO transactions (user_id, reference, kind, amount_cents, metadata)
                VALUES (:u, :ref, 'data_bundle', :amount, CAST(:meta AS jsonb))
                """)
                .param("u", userId).param("ref", reference).param("amount", bundle.amountCents())
                .param("meta", json.writeValueAsString(Map.of("bundleId", bundle.id(), "bytes", bundle.bytes())))
                .update();

        if (!paystackConfigured()) {
            if (prod) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "payments_unavailable", "Payments are not configured");
            }
            log.warn("PAYSTACK_SECRET_KEY not set; returning dev-mode purchase (development only)");
            return new PurchaseResult(reference, null, true);
        }

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("email", email);
        request.put("amount", bundle.amountCents()); // Paystack uses the smallest unit (cents)
        request.put("currency", "ZAR");
        request.put("reference", reference);
        request.put("metadata", Map.of("userId", userId.toString(), "bundleId", bundle.id()));
        if (paystack.callbackUrl() != null && !paystack.callbackUrl().isBlank()) {
            request.put("callback_url", paystack.callbackUrl());
        }

        JsonNode response;
        try {
            response = http.post().uri(paystack.baseUrl() + "/transaction/initialize")
                    .header("Authorization", "Bearer " + paystack.secretKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RuntimeException e) {
            // Network failure, timeout or a 4xx/5xx from Paystack: never leave the transaction pending.
            return failProvider(reference, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        if (response == null || !response.path("status").asBoolean(false)) {
            return failProvider(reference, response == null ? "empty response" : response.path("message").asText());
        }
        return new PurchaseResult(reference, response.path("data").path("authorization_url").asText(), null);
    }

    private PurchaseResult failProvider(String reference, String detail) {
        log.error("Paystack initialize failed for {}: {}", reference, detail);
        jdbc.sql("UPDATE transactions SET status = 'failed' WHERE reference = :ref").param("ref", reference).update();
        throw new ApiException(HttpStatus.BAD_GATEWAY, "payment_provider_error", "Payment provider error");
    }

    record TxRow(UUID id, UUID userId, long amountCents, String currency, String status, String metadata) {}

    /**
     * Credits a successful payment exactly once. Safe to repeat for the same reference (Paystack retries
     * webhooks), because only a 'pending' row can move to 'success'.
     */
    @Transactional
    public String settle(String reference, long paidAmountCents, String currency) throws JsonProcessingException {
        TxRow tx = jdbc.sql("""
                SELECT id, user_id, amount_cents, currency, status, metadata::text AS metadata
                FROM transactions WHERE reference = :ref FOR UPDATE
                """)
                .param("ref", reference).query(TxRow.class).optional().orElse(null);
        if (tx == null) {
            return "unknown_reference";
        }
        if (!"pending".equals(tx.status())) {
            return "already_processed";
        }
        if (paidAmountCents != tx.amountCents() || !tx.currency().equals(currency)) {
            jdbc.sql("""
                    UPDATE transactions SET status = 'failed', metadata = metadata || CAST(:extra AS jsonb) WHERE id = :id
                    """)
                    .param("id", tx.id())
                    .param("extra", json.writeValueAsString(Map.of("failure", "amount_mismatch",
                            "paidAmountCents", paidAmountCents, "currency", String.valueOf(currency))))
                    .update();
            return "amount_mismatch";
        }
        long bytes = json.readTree(tx.metadata()).path("bytes").asLong();
        jdbc.sql("UPDATE transactions SET status = 'success', settled_at = now() WHERE id = :id")
                .param("id", tx.id()).update();
        jdbc.sql("""
                INSERT INTO user_data_credits (user_id, bytes_balance) VALUES (:u, :b)
                ON CONFLICT (user_id) DO UPDATE
                  SET bytes_balance = user_data_credits.bytes_balance + EXCLUDED.bytes_balance, updated_at = now()
                """)
                .param("u", tx.userId()).param("b", bytes).update();
        return "credited";
    }
}
