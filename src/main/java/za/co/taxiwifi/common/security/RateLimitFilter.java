package za.co.taxiwifi.common.security;

import java.io.IOException;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Fixed-window rate limit in Redis, shared across app instances.
 * Many routers sit behind the same mobile-carrier NAT IP, so requests are limited per
 * device ID when one is sent, otherwise per IP. OTP endpoints get a stricter limit.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final StringRedisTemplate redis;
    private final int perMinute;
    private final int otpPerMinute;

    public RateLimitFilter(StringRedisTemplate redis, int perMinute, int otpPerMinute) {
        this.redis = redis;
        this.perMinute = perMinute;
        this.otpPerMinute = otpPerMinute;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String deviceId = request.getHeader(DeviceAuthenticationFilter.DEVICE_ID_HEADER);
        String who = deviceId != null ? "dev:" + deviceId : "ip:" + request.getRemoteAddr();
        long window = System.currentTimeMillis() / 60_000;

        if (overLimit("rl:all:" + who + ":" + window, perMinute)
                || (request.getRequestURI().startsWith("/api/auth/otp")
                    && overLimit("rl:otp:" + who + ":" + window, otpPerMinute))) {
            response.setHeader("Retry-After", "60");
            JsonErrorWriter.write(response, 429, "rate_limited", "Too many requests");
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean overLimit(String key, int limit) {
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1) {
                redis.expire(key, Duration.ofSeconds(70));
            }
            return count != null && count > limit;
        } catch (RuntimeException e) {
            // If Redis is down, don't take the whole API down with it.
            log.warn("Rate limiter unavailable: {}", e.getMessage());
            return false;
        }
    }
}
