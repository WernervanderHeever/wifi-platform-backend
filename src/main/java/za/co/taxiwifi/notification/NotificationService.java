package za.co.taxiwifi.notification;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import za.co.taxiwifi.common.AppProperties;

/**
 * SMS (OTP codes) and push notifications. Providers are pluggable: with none configured,
 * messages are recorded as "skipped" so the rest of the system still works in development.
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    public enum Status { SENT, FAILED, SKIPPED, QUEUED }

    private final JdbcClient jdbc;
    private final AppProperties.Sms sms;
    private final RestClient http;

    public NotificationService(JdbcClient jdbc, AppProperties props, RestClient.Builder builder) {
        this.jdbc = jdbc;
        this.sms = props.sms();
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = builder.requestFactory(factory).build();
    }

    /**
     * Sends an SMS. Never throws: a failed SMS must not break the caller's request.
     * The message body may contain an OTP, so it is never stored or logged.
     */
    public Status sendSms(String phone, String message) {
        Status status;
        String error = null;
        if (sms.apiUrl() == null || sms.apiUrl().isBlank()) {
            status = Status.SKIPPED;
            error = "no SMS provider configured";
        } else {
            try {
                // Generic JSON gateway (SMSPortal, Clickatell, Infobip...). Adapt to your provider's API.
                http.post().uri(sms.apiUrl())
                        .header("Authorization", "Bearer " + sms.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("to", phone, "content", message))
                        .retrieve()
                        .toBodilessEntity();
                status = Status.SENT;
            } catch (RuntimeException e) {
                status = Status.FAILED;
                error = e.getClass().getSimpleName();
                log.warn("SMS send failed: {}", error);
            }
        }
        jdbc.sql("""
                INSERT INTO notifications (channel, body, status, error, sent_at)
                VALUES ('sms', '[redacted]', :status, :error, CASE WHEN :status = 'sent' THEN now() END)
                """)
                .param("status", status.name().toLowerCase())
                .param("error", error)
                .update();
        return status;
    }

    /** Records a push notification. FCM delivery (firebase-admin) plugs in here. */
    public Status queuePush(UUID userId, String title, String body) {
        Integer devices = jdbc.sql("SELECT count(*) FROM push_tokens WHERE user_id = :u")
                .param("u", userId).query(Integer.class).single();
        Status status = devices > 0 ? Status.QUEUED : Status.SKIPPED;
        jdbc.sql("""
                INSERT INTO notifications (user_id, channel, title, body, status)
                VALUES (:u, 'push', :title, :body, :status)
                """)
                .param("u", userId).param("title", title).param("body", body)
                .param("status", status.name().toLowerCase())
                .update();
        return status;
    }

    public void registerPushToken(UUID userId, String token, String platform) {
        jdbc.sql("""
                INSERT INTO push_tokens (user_id, token, platform) VALUES (:u, :t, :p)
                ON CONFLICT (user_id, token) DO NOTHING
                """)
                .param("u", userId).param("t", token).param("p", platform)
                .update();
    }
}
