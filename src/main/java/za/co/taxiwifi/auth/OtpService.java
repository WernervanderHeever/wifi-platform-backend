package za.co.taxiwifi.auth;

import java.security.SecureRandom;
import java.util.Map;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.AppProperties;
import za.co.taxiwifi.common.Hashing;
import za.co.taxiwifi.notification.NotificationService;

/**
 * One-time PINs kept in Redis. Only a hash of the code is stored, each code works once,
 * and both requests and wrong guesses are capped per phone number.
 */
@Service
public class OtpService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redis;
    private final NotificationService notifications;
    private final AppProperties.Otp cfg;

    public OtpService(StringRedisTemplate redis, NotificationService notifications, AppProperties props) {
        this.redis = redis;
        this.notifications = notifications;
        this.cfg = props.otp();
    }

    /** @return the plain OTP (callers only expose it in development). */
    public String issue(String phone) {
        String rateKey = "otp:req:" + phone;
        Long count = redis.opsForValue().increment(rateKey);
        if (count != null && count == 1) {
            redis.expire(rateKey, cfg.requestWindow());
        }
        if (count != null && count > cfg.maxRequests()) {
            throw ApiException.tooMany("Too many OTP requests. Try again later.");
        }

        String otp = String.format("%06d", RANDOM.nextInt(1_000_000));
        String key = "otp:" + phone;
        redis.delete(key);
        redis.opsForHash().putAll(key, Map.of("hash", hash(phone, otp), "attempts", "0"));
        redis.expire(key, cfg.ttl());

        notifications.sendSms(phone,
                "Your TaxiWiFi code is " + otp + ". It expires in " + cfg.ttl().toMinutes() + " minutes.");
        return otp;
    }

    /** Throws if the code is wrong, expired or has been guessed at too often. Consumes the code on success. */
    public void verify(String phone, String otp) {
        String key = "otp:" + phone;
        Object stored = redis.opsForHash().get(key, "hash");
        if (stored == null) {
            throw ApiException.badRequest("otp_invalid", "OTP expired or not requested");
        }
        long attempts = redis.opsForHash().increment(key, "attempts", 1);
        if (attempts > cfg.maxAttempts()) {
            redis.delete(key);
            throw ApiException.tooMany("Too many wrong attempts. Request a new OTP.");
        }
        if (!Hashing.constantTimeEquals(stored.toString(), hash(phone, otp))) {
            throw ApiException.badRequest("otp_invalid", "Incorrect OTP");
        }
        redis.delete(key);
    }

    private static String hash(String phone, String otp) {
        return Hashing.sha256Hex(phone + ":" + otp);
    }
}
