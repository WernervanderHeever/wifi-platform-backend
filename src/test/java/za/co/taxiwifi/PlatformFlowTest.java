package za.co.taxiwifi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import za.co.taxiwifi.common.Hashing;

/**
 * End-to-end tests of the main flows over real HTTP, against real Postgres and Redis.
 * Tests run in order and share state (routers, campaigns), like a real day on the platform.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "taxiwifi.otp.expose-in-response=true",
        "taxiwifi.admin-phones=+27820000001",
        "taxiwifi.paystack.secret-key=sk_test_dummy",
        "taxiwifi.paystack.base-url=http://127.0.0.1:9",   // nothing listens here: simulates Paystack being down
        "taxiwifi.rate-limit.per-minute=100000",
        "taxiwifi.rate-limit.otp-per-minute=100000",
})
@Import(TestcontainersConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PlatformFlowTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();

    Map<String, String> admin;
    Map<String, String> commuter;
    Map<String, String> device;
    Map<String, String> otherDevice;
    String deviceRouterId;

    record Resp(int status, JsonNode body) {}

    Resp call(String method, String path, Object body, Map<String, String> headers) throws Exception {
        String payload = body == null ? null : (body instanceof String s ? s : json.writeValueAsString(body));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .method(method, payload == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        if (headers != null) {
            headers.forEach(b::header);
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode node = r.body() == null || r.body().isBlank() ? json.nullNode() : json.readTree(r.body());
        return new Resp(r.statusCode(), node);
    }

    Resp call(String method, String path, Object body) throws Exception {
        return call(method, path, body, null);
    }

    Map<String, String> login(String phone) throws Exception {
        Resp r1 = call("POST", "/api/auth/otp/request", Map.of("phone", phone));
        assertThat(r1.status()).as(r1.body().toString()).isEqualTo(202);
        Resp r2 = call("POST", "/api/auth/otp/verify", Map.of("phone", phone, "otp", r1.body().path("devOtp").asText()));
        assertThat(r2.status()).as(r2.body().toString()).isEqualTo(200);
        return Map.of("Authorization", "Bearer " + r2.body().path("token").asText());
    }

    Map<String, String> registerRouter(String serial) throws Exception {
        Resp r = call("POST", "/api/devices/routers", Map.of("serial", serial, "vehicleReg", "CA 123-456"), admin);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        if (deviceRouterId == null) {
            deviceRouterId = r.body().path("router").path("id").asText();
        }
        return Map.of("X-Device-Id", serial, "X-Device-Key", r.body().path("deviceKey").asText());
    }

    @BeforeAll
    void setUp() throws Exception {
        admin = login("0820000001");
        commuter = login("+27 72 555 1234");
        device = registerRouter("RTR-0001");
        otherDevice = registerRouter("RTR-0002");
    }

    @Test
    @Order(1)
    void otpRejectsWrongCodeNormalisesPhoneAndIsSingleUse() throws Exception {
        Resp r1 = call("POST", "/api/auth/otp/request", Map.of("phone", "0611112222"));
        String code = r1.body().path("devOtp").asText();
        String wrong = code.equals("000000") ? "111111" : "000000";
        assertThat(call("POST", "/api/auth/otp/verify", Map.of("phone", "+27611112222", "otp", wrong)).status()).isEqualTo(400);

        Resp ok = call("POST", "/api/auth/otp/verify", Map.of("phone", "+27611112222", "otp", code));
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.body().path("user").path("phone").asText()).isEqualTo("+27611112222");

        assertThat(call("POST", "/api/auth/otp/verify", Map.of("phone", "+27611112222", "otp", code)).status()).isEqualTo(400);
    }

    @Test
    @Order(2)
    void otpRequestsAreRateLimitedPerPhone() throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            statuses.add(call("POST", "/api/auth/otp/request", Map.of("phone", "0831230000")).status());
        }
        assertThat(statuses).containsExactly(202, 202, 202, 429);
    }

    @Test
    @Order(3)
    void invalidPhoneMissingTokenAndWrongRoleAreRejected() throws Exception {
        assertThat(call("POST", "/api/auth/otp/request", Map.of("phone", "12345")).status()).isEqualTo(400);
        Resp me = call("GET", "/api/auth/me", null);
        assertThat(me.status()).isEqualTo(401);
        assertThat(me.body().path("error").asText()).isEqualTo("unauthorized");
        assertThat(call("POST", "/api/devices/routers", Map.of("serial", "XXXX"), commuter).status()).isEqualTo(403);
        assertThat(call("GET", "/api/auth/me", null, commuter).status()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void wrongDeviceKeyIsRejected() throws Exception {
        Resp r = call("POST", "/api/devices/heartbeat", Map.of(),
                Map.of("X-Device-Id", "RTR-0001", "X-Device-Key", "nope"));
        assertThat(r.status()).isEqualTo(401);
        // A commuter's token can't call device endpoints either.
        assertThat(call("POST", "/api/devices/heartbeat", Map.of(), commuter).status()).isEqualTo(403);
    }

    @Test
    @Order(5)
    void adCannotBeSkippedCompletionGrantsSessionAndQuotaIsEnforced() throws Exception {
        Resp camp = call("POST", "/api/ads/campaigns",
                Map.of("name", "Test campaign", "budgetCents", 1000, "cpvCents", 50), admin);
        assertThat(camp.status()).as(camp.body().toString()).isEqualTo(201);
        String campaignId = camp.body().path("id").asText();
        Resp ad = call("POST", "/api/ads/campaigns/" + campaignId + "/ads",
                Map.of("title", "Ad", "mediaUrl", "https://cdn.example.com/ad.mp4", "durationSec", 30), admin);
        assertThat(ad.status()).as(ad.body().toString()).isEqualTo(201);

        assertThat(call("GET", "/api/ads/manifest", null, device).body().path("ads")).hasSize(1);

        Resp view = call("POST", "/api/ads/views", Map.of("deviceMac", "AA:BB:CC:DD:EE:01"), device);
        assertThat(view.status()).as(view.body().toString()).isEqualTo(201);
        String viewId = view.body().path("viewId").asText();

        // Completing straight away is refused: the server clock says the ad hasn't played.
        Resp early = call("POST", "/api/ads/views/" + viewId + "/complete", null, device);
        assertThat(early.status()).isEqualTo(400);
        assertThat(early.body().path("error").asText()).isEqualTo("ad_not_finished");

        // Another router can't complete this router's view.
        assertThat(call("POST", "/api/ads/views/" + viewId + "/complete", null, otherDevice).status()).isEqualTo(404);

        backdateViews(31);
        Resp done = call("POST", "/api/ads/views/" + viewId + "/complete", null, device);
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        assertThat(done.body().path("granted").asBoolean()).isTrue();
        assertThat(done.body().path("session").path("deviceMac").asText()).isEqualTo("aa:bb:cc:dd:ee:01");

        assertThat(call("POST", "/api/ads/views/" + viewId + "/complete", null, device).status()).isEqualTo(409);

        Long spent = jdbc.sql("SELECT spent_cents FROM campaigns WHERE id = :id")
                .param("id", UUID.fromString(campaignId)).query(Long.class).single();
        assertThat(spent).isEqualTo(50L);

        // Usage: under quota allowed, stale report ignored, over quota cut off, other routers can't touch it.
        String sessionId = done.body().path("session").path("id").asText();
        long quota = done.body().path("session").path("quotaBytes").asLong();
        assertThat(usage(device, sessionId, 1000, 5000).path("allow").asBoolean()).isTrue();
        assertThat(usage(device, sessionId, 0, 0).path("remainingBytes").asLong()).isEqualTo(quota - 6000);
        JsonNode over = usage(device, sessionId, 0, quota);
        assertThat(over.path("allow").asBoolean()).isFalse();
        assertThat(over.path("status").asText()).isEqualTo("exhausted");
        assertThat(usage(otherDevice, sessionId, 0, 1).path("status").asText()).isEqualTo("unknown");
    }

    private void backdateViews(int seconds) {
        jdbc.sql("UPDATE ad_views SET started_at = now() - make_interval(secs => :s) WHERE status = 'started'")
                .param("s", seconds).update();
    }

    private JsonNode usage(Map<String, String> dev, String sessionId, long up, long down) throws Exception {
        Resp r = call("POST", "/api/data/usage",
                Map.of("reports", List.of(Map.of("sessionId", sessionId, "bytesUp", up, "bytesDown", down))), dev);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body().path("results").get(0);
    }

    @Test
    @Order(6)
    void advertiserBudgetIsNeverOverspent() throws Exception {
        Resp camp = call("POST", "/api/ads/campaigns",
                Map.of("name", "Tiny", "budgetCents", 100, "cpvCents", 100), admin);
        String id = camp.body().path("id").asText();
        jdbc.sql("UPDATE campaigns SET status = 'paused' WHERE id <> :id").param("id", UUID.fromString(id)).update();
        call("POST", "/api/ads/campaigns/" + id + "/ads",
                Map.of("title", "One view only", "mediaUrl", "https://cdn.example.com/b.mp4", "durationSec", 5), admin);

        String v1 = call("POST", "/api/ads/views", Map.of("deviceMac", "aa:bb:cc:dd:ee:02"), device).body().path("viewId").asText();
        String v2 = call("POST", "/api/ads/views", Map.of("deviceMac", "aa:bb:cc:dd:ee:03"), device).body().path("viewId").asText();
        backdateViews(10);

        // Complete both at the same moment.
        CompletableFuture<Resp> c1 = CompletableFuture.supplyAsync(() -> uncheckedCall("/api/ads/views/" + v1 + "/complete"));
        CompletableFuture<Resp> c2 = CompletableFuture.supplyAsync(() -> uncheckedCall("/api/ads/views/" + v2 + "/complete"));
        assertThat(c1.get(20, TimeUnit.SECONDS).status()).isEqualTo(200);
        assertThat(c2.get(20, TimeUnit.SECONDS).status()).isEqualTo(200);

        Long spent = jdbc.sql("SELECT spent_cents FROM campaigns WHERE id = :id")
                .param("id", UUID.fromString(id)).query(Long.class).single();
        assertThat(spent).isEqualTo(100L);
        // Budget used up: no more ads served.
        assertThat(call("POST", "/api/ads/views", Map.of("deviceMac", "aa:bb:cc:dd:ee:04"), device).status()).isEqualTo(404);
    }

    private Resp uncheckedCall(String path) {
        try {
            return call("POST", path, null, device);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @Order(7)
    void locationsAreIngestedPushedOverWebSocketAndFoundNearby() throws Exception {
        assertThat(call("POST", "/api/devices/heartbeat", Map.of("connectedUsers", 4), device).status()).isEqualTo(200);

        // Subscribe to the live feed around Cape Town CBD first.
        CompletableFuture<JsonNode> vehicleMessage = new CompletableFuture<>();
        CompletableFuture<Void> subscribed = new CompletableFuture<>();
        WebSocket ws = http.newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + port + "/api/geo/ws"), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                        try {
                            JsonNode msg = json.readTree(data.toString());
                            if ("subscribed".equals(msg.path("type").asText())) {
                                subscribed.complete(null);
                            } else if ("vehicle".equals(msg.path("type").asText())) {
                                vehicleMessage.complete(msg.path("data"));
                            }
                        } catch (Exception e) {
                            vehicleMessage.completeExceptionally(e);
                        }
                        socket.request(1);
                        return null;
                    }
                }).get(10, TimeUnit.SECONDS);
        ws.sendText("{\"type\":\"subscribe\",\"lat\":-33.92,\"lng\":18.42,\"radiusKm\":3}", true);
        subscribed.get(5, TimeUnit.SECONDS);

        Instant now = Instant.now();
        Resp post = call("POST", "/api/geo/locations", Map.of("points", List.of(
                Map.of("lat", -33.9249, "lng", 18.4241, "recordedAt", now.minusSeconds(10).toString()),
                Map.of("lat", -33.9180, "lng", 18.4233, "speedKmh", 32, "recordedAt", now.toString()))), device);
        assertThat(post.status()).as(post.body().toString()).isEqualTo(202);

        JsonNode pushed = vehicleMessage.get(5, TimeUnit.SECONDS);
        assertThat(pushed.path("lat").asDouble()).isEqualTo(-33.9180);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");

        Resp near = call("GET", "/api/geo/vehicles/nearby?lat=-33.92&lng=18.42&radiusKm=2", null);
        assertThat(near.status()).as(near.body().toString()).isEqualTo(200);
        assertThat(near.body().path("vehicles")).hasSize(1);
        assertThat(near.body().path("vehicles").get(0).path("id").asText()).isEqualTo(deviceRouterId);

        assertThat(call("GET", "/api/geo/vehicles/nearby?lat=-26.20&lng=28.04&radiusKm=5", null)
                .body().path("vehicles")).isEmpty();

        Resp future = call("POST", "/api/geo/locations", Map.of("points", List.of(
                Map.of("lat", 1, "lng", 1, "recordedAt", now.plusSeconds(3600).toString()))), device);
        assertThat(future.status()).isEqualTo(400);
    }

    @Test
    @Order(8)
    void paystackDownMarksPurchaseFailedAndWebhookCreditsExactlyOnce() throws Exception {
        Resp p = call("POST", "/api/billing/bundles/purchase",
                Map.of("bundleId", "500MB", "email", "rider@example.com"), commuter);
        // Paystack is unreachable in this test, so the purchase fails cleanly rather than with a 500.
        assertThat(p.status()).as(p.body().toString()).isEqualTo(502);
        String reference = jdbc.sql("SELECT reference FROM transactions ORDER BY created_at DESC LIMIT 1")
                .query(String.class).single();
        assertThat(jdbc.sql("SELECT status FROM transactions WHERE reference = :r").param("r", reference)
                .query(String.class).single()).isEqualTo("failed");

        // Pretend the user paid anyway, so the webhook can settle it.
        jdbc.sql("UPDATE transactions SET status = 'pending' WHERE reference = :r").param("r", reference).update();
        String payload = "{\"event\":\"charge.success\",\"data\":{\"reference\":\"" + reference
                + "\",\"amount\":2000,\"currency\":\"ZAR\"}}";
        String signature = Hashing.hmacSha512Hex("sk_test_dummy", payload.getBytes(StandardCharsets.UTF_8));

        assertThat(call("POST", "/api/billing/webhooks/paystack", payload,
                Map.of("x-paystack-signature", "x".repeat(128))).status()).isEqualTo(401);
        for (int i = 0; i < 2; i++) {
            assertThat(call("POST", "/api/billing/webhooks/paystack", payload,
                    Map.of("x-paystack-signature", signature)).status()).isEqualTo(200);
        }
        assertThat(call("GET", "/api/billing/me/balance", null, commuter).body().path("bytesBalance").asLong())
                .isEqualTo(500L * 1024 * 1024);
    }

    @Test
    @Order(9)
    void analyticsSummaryIsForAdminsOnly() throws Exception {
        assertThat(call("GET", "/api/analytics/summary", null, commuter).status()).isEqualTo(403);
        Resp s = call("GET", "/api/analytics/summary?days=1", null, admin);
        assertThat(s.status()).as(s.body().toString()).isEqualTo(200);
        assertThat(s.body().path("adViews").path("completed").asInt()).isEqualTo(3);
        // 50 + 100 + 0: the third view finished after the tiny campaign's budget ran out.
        assertThat(s.body().path("revenueCents").asLong()).isEqualTo(150L);
    }

    @Test
    @Order(10)
    void smsIsRecordedWithoutTheOtp() {
        List<String> bodies = jdbc.sql("SELECT body FROM notifications WHERE channel = 'sms'").query(String.class).list();
        assertThat(bodies).isNotEmpty().allMatch("[redacted]"::equals);
    }

    @Test
    @Order(11)
    void healthEndpointIsPublic() throws Exception {
        Resp h = call("GET", "/actuator/health", null);
        assertThat(h.status()).isEqualTo(200);
        assertThat(h.body().path("status").asText()).isEqualTo("UP");
    }
}
