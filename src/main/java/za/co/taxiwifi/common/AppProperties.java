package za.co.taxiwifi.common;

import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed view of the {@code taxiwifi.*} settings in application.yml. */
@ConfigurationProperties(prefix = "taxiwifi")
public record AppProperties(
        Jwt jwt,
        Otp otp,
        String adminPhones,
        Session session,
        RateLimit rateLimit,
        Mqtt mqtt,
        Paystack paystack,
        Sms sms) {

    public record Jwt(String secret, Duration expiry) {
        public Jwt {
            if (secret == null || secret.getBytes().length < 32) {
                throw new IllegalStateException("taxiwifi.jwt.secret (JWT_SECRET) must be at least 32 bytes");
            }
        }
    }

    public record Otp(Duration ttl, int maxRequests, Duration requestWindow, int maxAttempts, boolean exposeInResponse) {}

    public record Session(int freeQuotaMb, int freeMinutes, Duration sweepInterval) {}

    public record RateLimit(int perMinute, int otpPerMinute) {}

    public record Mqtt(String url, String username, String password) {}

    public record Paystack(String secretKey, String baseUrl, String callbackUrl) {}

    public record Sms(String apiUrl, String apiKey) {}

    /** Comma-separated E.164 numbers that become admins when they log in. */
    public Set<String> adminPhoneSet() {
        if (adminPhones == null || adminPhones.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(adminPhones.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
